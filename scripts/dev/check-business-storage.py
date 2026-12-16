#!/usr/bin/env python3
"""只读采集北京 DEV 指标，输出本地 JSON。仅保存上次 binlog 位置和当天累计量。"""
import json
import os
import shutil
import time
import subprocess
import urllib.request
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

MYSQL = 'scdp-beijing-business-mysql'
REDIS = 'rigour-runtime-redis-1'
ROOT = Path('/opt/rigour/supply-chain')
DAY_LIMIT = 5 * 1024**3


def run(*args):
    return subprocess.check_output(args, text=True, timeout=10, stderr=subprocess.DEVNULL).strip()


def sql(query):
    return run('docker', 'exec', MYSQL, 'mysql', '--defaults-extra-file=/run/secrets/admin.cnf',
               '-NBr', '-e', query)


def growth(previous, day, logs):
    """以文件位置累计，允许旧文件过期和正常轮转。缺测时明确标记。"""
    last = next(reversed(logs))
    anchor = previous.get('file')
    valid = anchor in logs and logs[anchor] >= previous['offset']
    same_day = previous.get('day') == day
    count = previous['bytes'] if same_day else 0
    if valid:
        names = list(logs)
        count += sum(logs[k] for k in names[names.index(anchor):]) - previous['offset']
    return dict(day=day, file=last, offset=logs[last], bytes=count,
                partial=not valid or (same_day and previous['partial']))


def disk_level(percent):
    return next((n for n in (85, 75, 60) if percent >= n), 0)


def check():
    os.umask(0o077)
    day = datetime.now(ZoneInfo('Asia/Shanghai')).date().isoformat()
    metrics, alerts = {}, []
    backup = ROOT / 'backups' / 'business-mysql'
    paths = {'host': '/', 'backup': backup if backup.exists() else ROOT}
    try:
        mounts = json.loads(run('docker', 'inspect', '-f', '{{json .Mounts}}', MYSQL))
        paths['mysql'] = next(m['Source'] for m in mounts if m['Destination'] == '/var/lib/mysql')
    except Exception:
        alerts.append('mysql_disk_unavailable')
    for key, path in paths.items():
        usage = shutil.disk_usage(path)
        percent = 100 * (usage.total - usage.free) / usage.total
        metrics[key + '_pct'] = round(percent, 2)
        level = disk_level(percent)
        if level:
            alerts.append(f'{key}_disk_{level}')
    latest = max((f.stat().st_mtime for f in backup.glob('dev-*.sql.zst')
                  if Path(str(f) + '.sha256').exists()), default=0)
    if time.time() - latest > 26 * 3600:
        alerts.append('backup_missing_or_stale')
    try:
        waits = sql('SELECT COUNT(*) FROM information_schema.innodb_trx '
                    'WHERE trx_wait_started <= NOW() - INTERVAL 60 SECOND')
        metrics['lock_wait_60s'] = int(waits)
        if int(waits):
            alerts.append('lock_wait')
        if sql('SELECT @@log_bin') == '1':
            state = ROOT / 'backups' / (MYSQL + '-binlog.json')
            old = json.loads(state.read_text()) if state.exists() else {}
            logs = {k: int(v) for k, v, *_ in (line.split() for line in sql('SHOW BINARY LOGS').splitlines())}
            current = growth(old, day, logs)
            tmp = state.with_suffix('.tmp')
            tmp.write_text(json.dumps(current))
            tmp.replace(state)
            metrics['binlog'] = current
            if old and old['file'] not in logs:
                alerts.append('binlog_gap')
            if current['bytes'] > DAY_LIMIT:
                alerts.append('binlog_over_5GiB')
        else:
            metrics['binlog'] = 'disabled'
    except Exception:
        alerts.append('mysql_probe_failed')
    try:
        info = run('docker', 'exec', REDIS, 'sh', '-c',
                   'REDISCLI_AUTH="$(cat /run/secrets/redis-password)" redis-cli info persistence')
        values = dict(line.split(':', 1) for line in info.splitlines() if ':' in line)
        ok = values.get('rdb_last_bgsave_status') == 'ok' and (
            values.get('aof_enabled') == '0' or values.get('aof_last_write_status') == 'ok')
        metrics['redis_persistence_ok'] = ok
        if not ok:
            alerts.append('redis_persistence')
    except Exception:
        alerts.append('redis_probe_failed')
    try:
        with urllib.request.urlopen('http://127.0.0.1:15100/auth/scdp/session', timeout=5) as r:
            session = json.load(r)
            metrics['session_ok'] = session.get('authenticated') is False and bool(session.get('csrfToken'))
            if not metrics['session_ok']:
                alerts.append('session_invalid')
    except Exception:
        alerts.append('session_probe_failed')
    return dict(metrics=metrics, alerts=alerts)


if __name__ == '__main__':
    try:
        report = check()
    except Exception:
        report = dict(alerts=['storage_probe_failed'])
    print(json.dumps(report))
    raise SystemExit(int(bool(report['alerts'])))
