"""Run as root on the production host with a reviewed tenant-specific policy and initial cache."""

import argparse
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import shutil
import subprocess
import tempfile
from uuid import UUID

parser = argparse.ArgumentParser()
for name in ("tenant", "connector", "mysql", "integration", "seed", "policy", "release", "migration"):
    parser.add_argument("--" + name, required=True)
parser.add_argument("--enable-compensation", action="store_true")
args = parser.parse_args()
tenant, connector = str(UUID(args.tenant)), str(UUID(args.connector))
if not re.fullmatch(r"[a-zA-Z0-9._-]+", args.release):
    parser.error("invalid release")
os.umask(0o077)
base = Path("/opt/rigour-dhb-audit")
base.mkdir(mode=0o755, exist_ok=True)
release = base / "releases" / args.release
release.mkdir(mode=0o755, parents=True, exist_ok=True)
base.chmod(0o755)
release.parent.chmod(0o755)
release.chmod(0o755)
src = Path(__file__).resolve().parent
user = "rigour-dhb-audit"
try:
    acct = pwd.getpwnam(user)
except KeyError:
    subprocess.run(
        [
            "useradd",
            "--system",
            "--user-group",
            "--home-dir",
            "/var/lib/" + user,
            "--shell",
            "/usr/sbin/nologin",
            user,
        ],
        check=True,
    )
    acct = pwd.getpwnam(user)
state = Path("/var/lib") / user
state.mkdir(mode=0o700, exist_ok=True)
os.chown(state, acct.pw_uid, acct.pw_gid)
for name in ("source.py", "model.py", "worker.py"):
    shutil.copyfile(src / name, release / name)
    (release / name).chmod(0o644)
with tempfile.TemporaryDirectory() as tmp:
    subprocess.run(["apt-get", "download", "python3-pymysql"], cwd=tmp, check=True)
    subprocess.run(
        ["dpkg-deb", "-x", str(next(Path(tmp).glob("*.deb"))), str(release / "vendor")], check=True
    )
(release / "vendor").chmod(0o755)
cfgdir = Path("/etc") / user
cfgdir.mkdir(mode=0o755, exist_ok=True)
cfgdir.chmod(0o755)
configfile = cfgdir / "config.json"


def docker(*args):
    return subprocess.check_output(["docker", *args])


def sql(statement):
    # Credentials stay inside the database container.
    return (
        subprocess.check_output(
            [
                "docker",
                "exec",
                "-i",
                args.mysql,
                "sh",
                "-c",
                'MYSQL_PWD="$(cat "$MYSQL_ROOT_PASSWORD_FILE")" exec mysql -uroot -NBr --default-character-set=utf8mb4',
            ],
            input=statement.encode(),
        )
        .decode()
        .strip()
    )


schema = "rigour_dhb_audit"
if configfile.exists():
    cfg = json.loads(configfile.read_text())
    if (cfg["tenant"], cfg["connector"]) != (tenant, connector):
        raise ValueError("existing install has different tenant or connector")
else:
    cfg = dict(tenant=tenant, connector=connector, db_password=secrets.token_urlsafe(36), auto_repair=False)
    if sql("select count(*) from information_schema.schemata where schema_name='rigour_dhb_audit'") != "0":
        raise ValueError("existing audit schema requires its original configuration")
info = json.loads(docker("inspect", args.integration))[0]
env = dict(s.split("=", 1) for s in info["Config"]["Env"])
endpoint, ref = sql(
    f"select base_url,auth_secret_ref from rigour_integration.integration_dhb_connector where tenant_id=UUID_TO_BIN('{tenant}') and id=UUID_TO_BIN('{connector}') and deleted_at is null"
).split("\t")
if not ref.startswith("env://") or not endpoint.startswith("https://"):
    raise ValueError("unsupported connector configuration")
nets = list(json.loads(docker("inspect", args.mysql))[0]["NetworkSettings"]["Networks"].values())
if len(nets) != 1:
    raise ValueError("select a single mysql bridge address")
ca = cfgdir / "mysql-ca.pem"
ca.write_bytes(docker("exec", args.mysql, "cat", "/var/lib/mysql/ca.pem"))
ca.chmod(0o644)
cfg.update(
    endpoint=endpoint,
    serial=env[ref[6:] + "_SERIAL_NUMBER"],
    password=env[ref[6:] + "_PASSWORD"],
    user="dhb_audit_reader",
    host=nets[0]["IPAddress"],
    schema=schema,
    ca=str(ca),
)
if args.enable_compensation:
    cfg["auto_repair"] = True
tmpfile = configfile.with_suffix(".tmp")
tmpfile.write_text(json.dumps(cfg))
tmpfile.replace(configfile)
login = "'dhb_audit_reader'@'" + nets[0]["Gateway"] + "'"
template = (
    (src / "views.sql")
    .read_text()
    .replace("@TENANT", "'" + tenant + "'")
    .replace("@CONNECTOR", "'" + connector + "'")
)
sql("USE rigour_integration;\n" + Path(args.migration).read_text())
sql(
    f"create database if not exists {schema} character set utf8mb4 collate utf8mb4_general_ci; alter database {schema} character set utf8mb4 collate utf8mb4_general_ci;use {schema};\nDROP PROCEDURE IF EXISTS request_refresh;DROP PROCEDURE IF EXISTS requeue;\n"
    + template
)
sql(
    f"CREATE USER IF NOT EXISTS {login} IDENTIFIED BY '{cfg['db_password']}' REQUIRE SSL; GRANT SELECT ON {schema}.* TO {login}; GRANT EXECUTE ON PROCEDURE {schema}.requeue TO {login}; GRANT EXECUTE ON PROCEDURE {schema}.request_refresh TO {login};"
)
for name, source in [("audit.sqlite", args.seed), ("policy.json", args.policy)]:
    dest = state / name
    if not dest.exists():
        shutil.copyfile(source, dest)
        os.chown(dest, acct.pw_uid, acct.pw_gid)
link = base / "next"
link.unlink(missing_ok=True)
link.symlink_to(release)
link.replace(base / "current")
for ext in ("service", "timer"):
    name = user + "." + ext
    shutil.copyfile(src / name, Path("/etc/systemd/system") / name)
    (Path("/etc/systemd/system") / name).chmod(0o644)
subprocess.run(["systemctl", "daemon-reload"], check=True)
