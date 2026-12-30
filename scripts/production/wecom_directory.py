"""CRM hourly reconciliation. Only publish a complete batch to the private RAM inbox."""
from concurrent.futures import ThreadPoolExecutor
import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid

from wecom_people import ZONE, api, contacts, departed_staff, expand_multi_accounts, match_accounts, publish, require, sales_context, staff

SCHEDULE_KEY = 'WECOM_DIRECTORY'


def pending(get):
    result = set()
    seen = set()
    cursor = ''
    while True:
        require(cursor not in seen and len(seen) < 10000, 'handover cursor')
        seen.add(cursor)
        page = get('externalcontact/get_unassigned_list', {'cursor': cursor, 'page_size': 100})
        items = page.get('info') or []
        for item in items:
            row = (item['external_userid'], item['handover_userid'], item['dimission_time'])
            require(all(row) and row not in result and type(row[-1]) is int, 'handover row')
            result.add(row)
        if page['is_last'] is True:
            return sorted(result)
        cursor = page['next_cursor']
        require(page['is_last'] is False and cursor and items, 'handover incomplete')


def users(get):
    ids = [k.casefold() for k in get('externalcontact/get_follow_user_list')['follow_user']]
    directory = get('user/list', department_id=1, fetch_child=1)['userlist']
    found = {u['userid'].casefold(): (u['userid'], u['name'], u['status']) for u in directory}
    require(ids and len(set(ids)) == len(ids) and len(found) == len(directory), 'invalid roster')
    return {k: found[k] for k in sorted(ids)}


def signature(tenant, sales, context):
    # Only fingerprint fields used for matching. No plaintext phone numbers in the cache.
    follow, depts, users, root = context
    inputs = [tenant, os.environ['WECOM_CORP_ID'], os.environ['WECOM_AGENT_ID'], sales, root,
              sorted(follow),
              sorted((k, d['name'], d.get('parentid')) for k, d in depts.items()),
              sorted((u['userid'], u['name'], u['status'], sorted(u['department']))
                     for u in users.values())]
    return hashlib.sha256(json.dumps(inputs, separators=(',', ':')).encode()).hexdigest()


def verified_sales(tenant, sales, get, path, now):
    context = sales_context(get)
    key = signature(tenant, sales, context)
    if path.is_file():
        previous = json.loads(path.read_bytes())
        if previous['signature'] == key and 0 <= now - previous['verified'] < 12 * 3600:
            expanded = expand_multi_accounts(sales, previous['matches'], context)
            print('reused verified roster', len(expanded), 'accounts', sum(len(v) for v in expanded.values()), flush=True)
            return dict(signature=key, verified=previous['verified'], matches=expanded)
    matches = match_accounts(sales, get, context=context)
    require(matches, 'no verified sales')
    return dict(signature=key, verified=now, matches=matches)


def collect(get, tenant):
    observed = int(time.time())
    rows = staff(tenant)
    test = os.environ.get('WECOM_TEST_EMPLOYEE_CODE')
    excluded = [r for r in rows if test and r[1] == test and r[2] == '测试打卡号']
    require(len(excluded) <= 1, 'test employee')
    sales = [r for r in rows if r not in excluded]
    cache = Path(os.environ['CRM_INBOX']).with_name('verified-sales.json')
    verified = verified_sales(tenant, sales, get, cache, observed)
    mapping = verified['matches']
    matched = {}
    for r in sales:
        raw = mapping.get(r[0])
        if not raw:
            continue
        uids = [raw] if isinstance(raw, str) else list(raw)
        for idx, uid in enumerate(uids):
            matched[uid.casefold()] = (r, idx == 0)
    directory = users(get)
    expected_total = sum(len([v] if isinstance(v, str) else v) for v in mapping.values())
    require(matched and len(matched) == expected_total and matched.keys() <= directory.keys(),
            'missing employee')
    labels = {t['id']: g['group_name'] + ' / ' + t['name']
              for g in get('externalcontact/get_corp_tag_list', {})['tag_group']
              for t in g['tag'] if not t.get('deleted')}
    waiting = pending(get)
    accounts, follows = [], []
    with ThreadPoolExecutor(max_workers=3) as pool:
        tasks = {k: pool.submit(contacts, get, uid, details=True)
                 for k, (uid, _, _) in directory.items()}
        for k, (uid, name, status) in directory.items():
            entry = matched.get(k)
            row, is_primary = entry if entry else (None, None)
            require(not row or status == 1, 'inactive seller')
            accounts.append(dict(uid=uid, name=row[2] if row else name, employee=row[0] if row else None,
                                 code=row[1] if row else None, department=row[4] if row else None,
                                 team=row[5] if row else None, enabled=status == 1, primary=is_primary))
            for key, item in tasks[k].result().items():
                c, f = item['external_contact'], item['follow_info']
                tags = [labels[t] for t in f.get('tag_id', []) if t in labels]
                follows.append(dict(uid=uid, external=key, added=f['createtime'], nickname=c.get('name'),
                                    avatar=c.get('avatar'), remark=f.get('remark'), tags=tags,
                                    description=f.get('description'), channel=f.get('add_way')))
    require(rows == staff(tenant) and directory == users(get)
            and verified['signature'] == signature(tenant, sales, sales_context(get)),
            'roster changed')
    require(waiting == pending(get), 'handover changed')
    if verified['verified'] == observed:
        publish(verified, cache)
    departed = [
        dict(code=r[0], name=r[1], department=r[2], team=r[3] or None, leaveDate=r[4] or None)
        for r in departed_staff(tenant)
    ]
    return dict(tenant=str(uuid.UUID(tenant)), company=os.environ['WECOM_CORP_ID'], observed=observed,
                excludedTestCode=test if excluded else None, accounts=accounts, follows=follows,
                pending=[dict(external=e, uid=u, leftAt=d) for e, u, d in waiting],
                departedStaff=departed)


def next_run_utc(enabled, mode, interval_minutes, daily_time, now_utc):
    if not enabled:
        return None
    if mode == 'DAILY' and daily_time:
        hh, mm = [int(x) for x in str(daily_time).split(':', 1)]
        local = now_utc.astimezone(ZONE)
        candidate = local.replace(hour=hh, minute=mm, second=0, microsecond=0)
        if candidate <= local:
            candidate = candidate + datetime.timedelta(days=1)
        return candidate.astimezone(datetime.timezone.utc)
    minutes = max(5, min(1440, int(interval_minutes or 5)))
    return now_utc + datetime.timedelta(minutes=minutes)


def _read_env_file(path):
    values = {}
    for line in Path(path).read_text(encoding='utf-8').splitlines():
        s = line.strip()
        if not s or s.startswith('#') or '=' not in s:
            continue
        k, v = s.split('=', 1)
        k = k.strip()
        v = v.strip()
        if len(v) >= 2 and v[0] == v[-1] and v[0] in ("'", '"'):
            v = v[1:-1]
        values[k] = v
    return values


def _schedule_db_exec(env_file, sql):
    creds = _read_env_file(env_file)
    user = creds['DB_USERNAME']
    password = creds['DB_PASSWORD']
    command = [
        'docker', 'exec', '-i', 'rigour-runtime-mysql-1', 'sh', '-ec',
        'read -r MYSQL_PWD; export MYSQL_PWD; exec mysql -h rigour-runtime-mysql-1 -NBr --default-character-set=utf8mb4 -u "$1" rigour_integration',
        'mysql', user,
    ]
    res = subprocess.run(command, input=password + '\n' + sql, text=True, capture_output=True, check=True, timeout=20)
    return res.stdout.splitlines()


def _sql_str(val):
    if val is None:
        return 'NULL'
    s = str(val).replace('\\', '\\\\').replace("'", "''")
    return "'" + s[:450] + "'"


def _fmt_utc(dt):
    if dt is None:
        return 'NULL'
    return "'" + dt.astimezone(datetime.timezone.utc).strftime('%Y-%m-%d %H:%M:%S.%f') + "'"


def _run_scheduled(tenant_raw):
    env_file = os.environ.get('INTEGRATION_ENV_FILE')
    if not env_file or not Path(env_file).is_file():
        batch = collect(api(), tenant_raw)
        publish(batch, Path(os.environ['CRM_INBOX']))
        print('complete', batch['observed'], len(batch['accounts']), len(batch['follows']), len(batch['pending']))
        return

    tenant = str(uuid.UUID(tenant_raw))
    rows = _schedule_db_exec(env_file, f"""
        SELECT JSON_OBJECT(
            'enabled', enabled,
            'mode', mode,
            'intervalMinutes', interval_minutes,
            'dailyTime', daily_time,
            'runningJobId', running_job_id,
            'due', IF(next_run_at IS NULL OR next_run_at <= UTC_TIMESTAMP(6), 1, 0),
            'staleLock', IF(running_job_id IS NOT NULL AND heartbeat_at < DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 15 MINUTE), 1, 0)
        )
        FROM integration_sync_schedule
        WHERE tenant_id='{tenant}' AND scope_key='{SCHEDULE_KEY}';
    """)
    if not rows:
        # 尚未在同步中心创建配置时，按原有逻辑直接执行采集
        batch = collect(api(), tenant_raw)
        publish(batch, Path(os.environ['CRM_INBOX']))
        print('complete', batch['observed'], len(batch['accounts']), len(batch['follows']), len(batch['pending']))
        return

    plan = json.loads(rows[0])
    if plan.get('staleLock') == 1:
        _schedule_db_exec(env_file, f"""
            UPDATE integration_sync_schedule
            SET running_job_id=NULL, last_status='FAILED',
                last_message='上次采集超时未正常结束，已自动恢复调度锁',
                next_run_at=UTC_TIMESTAMP(6)
            WHERE tenant_id='{tenant}' AND scope_key='{SCHEDULE_KEY}'
              AND running_job_id IS NOT NULL
              AND heartbeat_at < DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 15 MINUTE);
        """)
        plan['runningJobId'] = None
        plan['due'] = 1

    if plan.get('runningJobId'):
        return
    if not plan.get('enabled'):
        return
    if plan.get('due') != 1:
        return

    job_id = str(uuid.uuid4())
    claimed = _schedule_db_exec(env_file, f"""
        UPDATE integration_sync_schedule
        SET running_job_id='{job_id}', last_started_at=UTC_TIMESTAMP(6), heartbeat_at=UTC_TIMESTAMP(6),
            last_status='RUNNING', last_finished_at=NULL,
            last_message='正在从企业微信采集客户目录…', next_run_at=NULL
        WHERE tenant_id='{tenant}' AND scope_key='{SCHEDULE_KEY}'
          AND enabled=1 AND running_job_id IS NULL
          AND (next_run_at IS NULL OR next_run_at <= UTC_TIMESTAMP(6));
        SELECT ROW_COUNT();
    """)
    if not claimed or claimed[-1].strip() != '1':
        return

    status = 'SUCCEEDED'
    message = ''
    try:
        batch = collect(api(), tenant_raw)
        publish(batch, Path(os.environ['CRM_INBOX']))
        accounts_cnt = len(batch['accounts'])
        follows_cnt = len(batch['follows'])
        pending_cnt = len(batch['pending'])
        message = f'已同步 {accounts_cnt} 个账号 · {follows_cnt} 条客户关系 · {pending_cnt} 条离职待分配'
        print('complete', batch['observed'], accounts_cnt, follows_cnt, pending_cnt)
    except Exception as exc:
        status = 'FAILED'
        reason = 'mobile quota' if str(exc) == 'user/getuserid error 45009' else type(exc).__name__
        message = f'采集失败：{reason}'
        print('collection failed', reason, file=sys.stderr)
    finally:
        latest_rows = _schedule_db_exec(env_file, f"""
            SELECT JSON_OBJECT('enabled', enabled, 'mode', mode, 'intervalMinutes', interval_minutes, 'dailyTime', daily_time)
            FROM integration_sync_schedule
            WHERE tenant_id='{tenant}' AND scope_key='{SCHEDULE_KEY}';
        """)
        latest = json.loads(latest_rows[0]) if latest_rows else plan
        now_utc = datetime.datetime.now(datetime.timezone.utc)
        nxt = next_run_utc(
            bool(latest.get('enabled')),
            latest.get('mode') or 'FIXED_DELAY',
            latest.get('intervalMinutes'),
            latest.get('dailyTime'),
            now_utc,
        )
        _schedule_db_exec(env_file, f"""
            UPDATE integration_sync_schedule
            SET running_job_id=NULL, last_finished_at=UTC_TIMESTAMP(6),
                last_status='{status}', last_message={_sql_str(message)},
                next_run_at={_fmt_utc(nxt)}
            WHERE tenant_id='{tenant}' AND scope_key='{SCHEDULE_KEY}' AND running_job_id='{job_id}';
        """)
    if status != 'SUCCEEDED':
        sys.exit(1)


if __name__ == '__main__':
    if '--scheduled' in sys.argv[1:]:
        _run_scheduled(os.environ['WECOM_TENANT_ID'])
    else:
        try:
            batch = collect(api(), os.environ['WECOM_TENANT_ID'])
            publish(batch, Path(os.environ['CRM_INBOX']))
            print('complete', batch['observed'], len(batch['accounts']), len(batch['follows']), len(batch['pending']))
        except Exception as exc:
            reason = 'mobile quota' if str(exc) == 'user/getuserid error 45009' else type(exc).__name__
            print('collection failed', reason, file=sys.stderr)
            sys.exit(1)
