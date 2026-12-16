#!/usr/bin/env bash
# 仅在北京 DEV 主机本地执行。超过七天的文件只报告，不自动删除。
set -euo pipefail
umask 077
export TZ=Asia/Shanghai
db=scdp-beijing-business-mysql
dir=/opt/rigour/supply-chain/backups/business-mysql
schemas=(rigour_bi rigour_crm rigour_erp rigour_hr rigour_iam rigour_integration rigour_order rigour_sales rigour_settings)
mkdir -p "$dir"
cd "$dir"
exec 9>.backup.lock
flock -n 9 || exit 2
file="dev-$(date +%Y%m%d-%H%M%S).sql.zst"
test ! -e "$file"
test ! -e "$file.partial"
# 写入前为业务至少预留 25% 文件系统空间，压缩流也设置上限。
read -r total free < <(df -Pk . | awk 'END {print $2, $4}')
limit=$((free - total / 4))
if ((limit < 1048576)); then
  echo "insufficient backup space" >&2
  exit 1
fi
docker exec "$db" mysqldump --defaults-extra-file=/run/secrets/admin.cnf \
  --single-transaction --quick --no-tablespaces --routines --events --triggers \
  --hex-blob --set-gtid-purged=OFF --skip-add-drop-table --databases "${schemas[@]}" |
  (ulimit -f "$limit"; zstd -q -T1 -3 -c >"$file.partial")
zstd -tq "$file.partial"
mv -n "$file.partial" "$file"
sha256sum "$file" >"$file.sha256"
sha256sum -c "$file.sha256"
du -h "$file"
find . -maxdepth 1 -name 'dev-*.sql.zst' -mmin +10080 -printf 'review-expired %f\n'
