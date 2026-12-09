#!/usr/bin/env python3
"""Read a single sales user's mobile work events by occurrence time. All output timestamps are UTC."""
import argparse
from datetime import datetime, timedelta, timezone
import subprocess
import sys
from uuid import UUID


def utc_timestamp(value):
    try:
        moment = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if moment.tzinfo is not None:
            utc = moment.astimezone(timezone.utc)
            if utc.year >= 1000:
                return utc
    except (ValueError, OverflowError):
        pass
    raise argparse.ArgumentTypeError("时间须包含时区，例如 2026-12-04T13:00:00+08:00")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--login-path", required=True, help="mysql_config_editor 中的只读账号配置名")
    parser.add_argument("--database", required=True, help="销售服务数据库名")
    parser.add_argument("--tenant", required=True, type=UUID, help="租户 UUID")
    parser.add_argument("--actor", required=True, type=UUID, help="销售登录账号的 IAM 用户 UUID")
    parser.add_argument("--from", dest="start", required=True, type=utc_timestamp, help="开始时间（含）")
    parser.add_argument("--to", dest="end", required=True, type=utc_timestamp, help="结束时间（不含）")
    parser.add_argument("--limit", type=int, default=500, help="行数限制，默认 500，最多 2000")
    args = parser.parse_args()
    if not timedelta(0) < args.end - args.start <= timedelta(hours=48):
        parser.error("时间范围须大于 0 且不超过 48 小时")
    if not 1 <= args.limit <= 2000:
        parser.error("查询行数须在 1 至 2000 之间")

    # Only canonical UUID, UTC datetime and integer values are interpolated into SQL.
    query = f"""
        SELECT occurred_at AS occurred_utc, received_at AS received_utc, action, stage, reason,
               platform, build, requested_at AS requested_utc, sampled_at AS sampled_utc,
               duration_ms, accuracy_meters, distance_meters, event_count, http_status, service_code,
               request_id, BIN_TO_UUID(event_id) AS event_id, BIN_TO_UUID(work_day_id) AS work_day_id,
               BIN_TO_UUID(visit_id) AS visit_id, store_id, operation_id
        FROM sales_work_diagnostic_event
        WHERE tenant_id = UUID_TO_BIN('{args.tenant}') AND actor_id = UUID_TO_BIN('{args.actor}')
          AND occurred_at >= '{args.start:%Y-%m-%d %H:%M:%S.%f}'
          AND occurred_at < '{args.end:%Y-%m-%d %H:%M:%S.%f}'
        ORDER BY occurred_at, event_id
        LIMIT {args.limit + 1}
    """
    try:
        result = subprocess.run(["mysql", f"--login-path={args.login_path}",
                                 f"--database={args.database}", "--batch", "--column-names",
                                 "--connect-timeout=8", "--default-character-set=utf8mb4"],
                                input=query, stdout=subprocess.PIPE, text=True)
    except FileNotFoundError:
        parser.exit(1, "未找到 mysql 客户端。\n")
    if result.returncode:
        return result.returncode
    lines = result.stdout.splitlines()
    for line in lines[:args.limit + 1]:  # The first line contains column names.
        print(line)
    if len(lines) > args.limit + 1:
        print(f"已达到 {args.limit} 行上限，缩小时间范围可查看其余事件。", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
