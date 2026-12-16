#!/usr/bin/env bash
# 仅限开发机无网络、无端口的试验库，拒绝对共享业务库执行。
set -euo pipefail
db=${1:?supply the isolated DEV container name}
[[ "$db" =~ ^scdp-binlog-dev-[0-9]+$ ]]
[[ $(docker inspect --format '{{.HostConfig.NetworkMode}}' "$db") == none ]]
mysql_local() {
    docker exec -i "$db" mysql --defaults-extra-file=/run/secrets/admin.cnf -NBr "$@"
}
[[ $(mysql_local -e 'SELECT @@log_bin,@@skip_networking,@@binlog_format,@@binlog_row_image' </dev/null) == $'1\t1\tROW\tFULL' ]]
mysql_local <<'SQL'
SET PERSIST max_binlog_size=134217728;
SET PERSIST binlog_expire_logs_seconds=604800;
SET PERSIST binlog_expire_logs_auto_purge=ON;
SET PERSIST binlog_transaction_compression=ON;
SQL
settings=$(mysql_local -e 'SELECT @@max_binlog_size,@@binlog_expire_logs_seconds,@@binlog_expire_logs_auto_purge,@@binlog_transaction_compression,@@binlog_row_image' </dev/null)
[[ "$settings" == $'134217728\t604800\t1\t1\tFULL' ]]
echo "$settings"
