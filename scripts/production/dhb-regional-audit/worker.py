"""Audit finished scheduled jobs and publish newly actionable differences."""

import hashlib
import json
import os
from pathlib import Path
import sqlite3
import sys
from datetime import datetime, timedelta, timezone

from model import CN, compare
from source import Source

STATE = Path(os.environ.get("STATE_DIRECTORY", "/var/lib/rigour-dhb-audit"))
TABLES = ("orders", "history", "cash", "cities", "departments", "areas", "board", "payments", "work", "manual")


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


def dbstate():
    db = sqlite3.connect(STATE / "audit.sqlite", timeout=30)
    db.executescript("""
        create table if not exists detail(no text primary key,version text,body text);
        create table if not exists pending_source(job text primary key,body text);
        create table if not exists runs(job text primary key, finished text, refresh integer, result text);
        create table if not exists attempts(key text primary key, job text);
        create table if not exists events(id integer primary key, job text, body text);
        create table if not exists active(key text primary key, body text);
        create table if not exists meta(key text primary key,value text);
    """)
    return db


def report(db):
    row = db.execute("select job,finished,refresh,result from runs order by finished desc limit 1").fetchone()
    if row:
        print(encode(dict(job=row[0], finished_utc=row[1], refresh=row[2], report=json.loads(row[3]))))


def key(item):
    return hashlib.sha256(
        encode({k: v for k, v in item.items() if k not in {"reason", "action", "region"}}).encode()
    ).hexdigest()


def events(db, job, findings):
    previous = dict(db.execute("select key,body from active"))
    current = {key(item): encode(item) for item in findings}
    for k, body in current.items():
        if previous.get(k) != body:
            db.execute("insert into events(job,body) values (?,?)", (job, body))
    for k, body in previous.items():
        if k not in current:
            item = json.loads(body)
            item["reason"] = "复核已消除：" + item["reason"]
            db.execute("insert into events(job,body) values (?,?)", (job, encode(item)))
            db.execute("delete from attempts where key=?", (k,))
    db.execute("delete from active")
    db.executemany("insert into active values (?,?)", current.items())


def run(db):
    import pymysql

    cfg = json.loads((Path(os.environ["CREDENTIALS_DIRECTORY"]) / "config").read_text())
    mysql = pymysql.connect(
        host=cfg["host"],
        user=cfg["user"],
        password=cfg["db_password"],
        database=cfg["schema"],
        ssl={"ca": cfg["ca"], "check_hostname": False},
        charset="utf8mb4",
        connect_timeout=10,
        cursorclass=pymysql.cursors.DictCursor,
        read_timeout=90,
        write_timeout=15,
    )
    cur = mysql.cursor()
    cur.execute("set session time_zone='+00:00'")
    last = db.execute("select finished,job from runs order by finished desc,job desc limit 1").fetchone()
    if last:
        cur.execute(
            "select * from jobs where (finished_at,job_id)>(%s,%s) order by finished_at,job_id limit 1", last
        )
    else:
        first = db.execute("select value from meta where key='first_job'").fetchone()
        if first:
            cur.execute("select * from jobs where job_id=%s", first)
        else:
            cur.execute("select * from jobs order by finished_at desc limit 1")
    job = cur.fetchone()
    if not job:
        if last and datetime.now(timezone.utc).replace(tzinfo=None) - datetime.fromisoformat(
            last[0]
        ) > timedelta(minutes=45):
            raise ValueError("业务定时同步已超过 45 分钟没有完成新批次")
        return
    ident, finished = job["job_id"], job["finished_at"]
    cur.execute(
        "select * from refreshes where started_time>=%s and status_code='SUCCESS' and completed_time is not null order by started_time limit 1",
        (finished,),
    )
    refresh = cur.fetchone()
    delay = datetime.now(timezone.utc).replace(tzinfo=None) - finished
    later = delay > timedelta(minutes=30)
    with db:
        db.execute("insert or ignore into meta values ('first_job',?)", (ident,))
    mysql.commit()
    if not later and job["status"] == "SUCCEEDED":
        saved = db.execute("select body from pending_source where job=?", (ident,)).fetchone()
        source = json.loads(saved[0]) if saved else {}
        if source.get("format_version") != 3:
            source = Source(cfg).snapshot(db)
            if not source["orders"]:
                raise ValueError("来源订单清单为空，未执行补偿")
            with db:
                db.execute("insert or replace into pending_source values (?,?)", (ident, encode(source)))
        if not refresh:
            return
    else:
        reason = "未在时限内取得配套来源与看板快照" if later else "业务定时任务失败"
        error = dict(no=ident, kind="批次未完成核对", reason=reason)
        with db:
            db.execute("delete from pending_source where job=?", (ident,))
            db.execute("insert into events(job,body) values (?,?)", (ident, encode(error)))
            db.execute(
                "insert into runs values (?,?,?,?)",
                (ident, str(finished), None, encode(dict(issues=[error]))),
            )
        return
    mysql.commit()
    # Read all dimensions, documents and allocations from the same committed snapshot.
    cur.execute("start transaction with consistent snapshot, read only")
    data = {}
    for table in TABLES:
        cur.execute("select * from " + table)
        data[table] = cur.fetchall()
    mysql.commit()
    policy = json.loads((STATE / "policy.json").read_text())
    prior = db.execute(
        "select result from runs where refresh is not null order by finished desc limit 1"
    ).fetchone()
    if prior:
        last = json.loads(prior[0])
        policy["bindings"] = last.get("bindings", policy.get("bindings", {}))
        policy["departments"] = last.get("departments", {})
    result = compare(source, data, policy, datetime.now(CN).date().isoformat())
    started = (
        (job["started_at"] - timedelta(minutes=2))
        .replace(tzinfo=timezone.utc)
        .astimezone(CN)
        .strftime("%Y-%m-%d %H:%M:%S")
    )
    work = {(r["object_type"], r["source_id"]): r for r in data["work"]}
    manual = {r["source_id"] for r in data["manual"]}
    findings = []
    unstable = set()
    refresh_requested = False
    for item in result["issues"]:
        if item.get("known"):
            continue
        doc = item["no"]
        origin = source["orders"].get(doc) or source["pending"].get(doc) or source["confirmed"].get(doc) or {}
        if origin.get("UpdateDate", "") >= started:
            unstable.add(doc)
            item["reason"] += "（业务任务启动后来源有更新，下轮复核）"
            continue
        action = item.get("action")
        record = work.get((action, doc))
        marker = key(item)
        attempt = db.execute("select job from attempts where key=?", (marker,)).fetchone()
        if attempt:
            item["reason"] += "；已提交常规同步，复核差异仍存在，需人工核对"
        elif action == "BI" and cfg.get("auto_repair"):
            if not refresh_requested:
                cur.execute("call request_refresh()")
                cur.fetchone()
                while cur.nextset():
                    pass
                mysql.commit()
                refresh_requested = True
            item["reason"] += "；已交由常规 BI 刷新复核"
            db.execute("insert into attempts values (?,?)", (marker, ident))
        elif (
            cfg.get("auto_repair")
            and record
            and record["applied"]
            and record["retry_policy"] == "AUTO"
            and doc not in manual
        ):
            updated = record["source_updated_at"]
            version = (
                updated.replace(tzinfo=timezone.utc).astimezone(CN).strftime("%Y-%m-%d %H:%M:%S")
                if updated
                else ""
            )
            if version and version == origin.get("UpdateDate"):
                status = "pend_receipt" if doc in source["pending"] else "pend_receipted"
                cur.execute(
                    "call requeue(%s,%s,%s,%s,%s,%s)",
                    (
                        action,
                        doc,
                        record["fingerprint"],
                        origin.get("OrdersNum", doc),
                        status,
                        origin.get("Amount", 0),
                    ),
                )
                queued = cur.fetchone()["queued"]
                while cur.nextset():
                    pass
                mysql.commit()
                if queued:
                    db.execute("insert into attempts values (?,?)", (marker, ident))
                    item["reason"] += "；已提交原单重同步，等待后续批次验收"
        if action in {"SALES_ORDER", "RECEIPT"} and "；" not in item["reason"]:
            if doc in manual or record and record["retry_policy"] != "AUTO":
                detail = "原记录受人工处理保护"
            elif not record:
                detail = "队列缺少可验证的来源原文"
            elif not record["applied"]:
                detail = "已有同步任务等待处理"
            elif not cfg.get("auto_repair"):
                detail = "本轮仅核验"
            else:
                detail = "队列版本或原单字段已变化，下轮复核"
            item["reason"] += "；" + detail
        findings.append(item)
    with db:
        waiting = [
            json.loads(r[0])
            for r in db.execute("select body from active")
            if json.loads(r[0]).get("no") in unstable
        ]
        events(db, ident, findings + waiting)
        db.execute("delete from pending_source where job=?", (ident,))
        db.execute("insert into runs values (?,?,?,?)", (ident, str(finished), refresh["id"], encode(result)))
        db.execute("delete from meta where key='error'")
    print(encode(dict(job=ident, refresh=refresh["id"], source=source["total"], exceptions=len(findings))))


if __name__ == "__main__":
    db = dbstate()
    if sys.argv[1:] == ["report"]:
        report(db)
    elif sys.argv[1:2] == ["events"]:
        for i, j, s in db.execute(
            "select id,job,body from events where id>? order by id", (int(sys.argv[2]),)
        ):
            print(encode(dict(id=i, job=j, item=json.loads(s))))
    else:
        try:
            run(db)
        except Exception as exc:
            db.rollback()
            # Persist the class and sanitized diagnostic, never credentials or upstream payloads.
            msg = str(exc) if isinstance(exc, ValueError) else type(exc).__name__
            prior = db.execute("select value from meta where key='error'").fetchone()
            if not prior or prior[0] != msg:
                with db:
                    db.execute(
                        "insert into events(job,body) values (?,?)",
                        ("worker", encode(dict(kind="对账执行失败", reason=msg))),
                    )
                    db.execute("insert or replace into meta values ('error',?)", (msg,))
            raise
