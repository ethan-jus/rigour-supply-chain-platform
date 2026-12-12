"""Read signed DHB pages and cache versioned order details. No source writes."""

import concurrent.futures
import hashlib
import json
import time
import urllib.request


class Source:
    def __init__(self, cfg):
        self.url = cfg["endpoint"]
        if not self.url.startswith("https://"):
            raise ValueError("订货宝接口必须使用 HTTPS")
        self.token = self.call("getTokenValue", {"SerialNumber": cfg["serial"], "Password": cfg["password"]})[
            "rData"
        ]["token"]

    def call(self, method, params):
        request = urllib.request.Request(
            self.url,
            data=json.dumps({"f": method, "v": params}).encode(),
            headers={"Content-Type": "application/json"},
        )
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=35) as response:
                    body = json.load(response)
                break
            except (TimeoutError, OSError):
                if attempt == 2:
                    raise
                time.sleep(attempt + 1)
        if body.get("rStatus") != 100:
            raise ValueError(f"{method} 来源返回状态 {body.get('rStatus')}")
        return body

    def pages(self, method, key, **params):
        result = {}
        total = None
        while total is None or len(result) < total:
            page = self.call(method, dict(params, sKey=self.token, begin=len(result), step=500))
            count = int(page["rTotal"])
            if count < 0 or total is not None and total != count:
                raise ValueError(f"{method} 分页总数变化")
            total = count
            rows = page["rData"]
            if not isinstance(rows, list) or len(rows) != min(500, total - len(result)):
                raise ValueError(f"{method} 分页不完整")
            for row in rows:
                ident = row[key]
                if not ident or ident in result:
                    raise ValueError(f"{method} 单号缺失或重复")
                result[ident] = row
        return result

    def snapshot(self, db):
        listed = self.pages(
            "getOrderList", "OrderSN", order_status_val="all", exceptionStatus="all", apiStatus="all"
        )
        confirmed, pending, cancelled = (
            self.pages("getReceiptsList", "ReceiptsNum", status=status)
            for status in ("pend_receipted", "pend_receipt", "canceled")
        )
        if confirmed.keys() & pending.keys() or (confirmed.keys() | pending.keys()) & cancelled.keys():
            raise ValueError("来源收款状态在分页期间变更")
        cached = {n: (v, json.loads(s)) for n, v, s in db.execute("select no,version,body from detail")}
        # Some upstream edits retain their list version. Spread direct detail checks across a day.
        db.execute("create table if not exists detail_due(no text primary key, due integer not null)")
        now = int(time.time())
        db.executemany(
            "insert or ignore into detail_due values (?,?)",
            ((n, now + int(hashlib.sha256(n.encode()).hexdigest()[:8], 16) % 86400) for n in cached),
        )
        due = dict(db.execute("select no,due from detail_due"))
        receipt_versions = {}
        for rows in (confirmed, pending, cancelled):
            for ref, v in rows.items():
                receipt_versions.setdefault(v["OrdersNum"], []).append(
                    (ref, v["UpdateDate"], str(v["Amount"]), v["TypeId"], rows is pending, rows is cancelled)
                )
        versions = {n: version(row, receipt_versions.get(n, [])) for n, row in listed.items()}
        orders, missing = {}, []
        for n, row in listed.items():
            if row["OrderStatus"] == "cancelled" and n not in receipt_versions:
                continue
            old = cached.get(n)
            if (
                old
                and due.get(n, 0) > now
                and old[0] == versions[n]
                and old[1]["OrderStatus"] == row["OrderStatus"]
            ):
                orders[n] = old[1]
            else:
                missing.append(n)

        def fetch(n):
            data = self.call("getOrderContent", {"orderSn": n, "sKey": self.token})["rData"]
            if isinstance(data, list):
                data = data[0]
            data = data.get("data", data)
            if (
                data["OrderSN"] != n
                or data["OrderStatus"] != listed[n]["OrderStatus"]
                or data["UpdateDate"] != listed[n]["OrderUpdateTime"]
            ):
                raise ValueError(f"{n} 清单和订单详情版本不一致")
            keys = (
                "OrderSN",
                "OrderStatus",
                "OrderDate",
                "UpdateDate",
                "DiscountTotal",
                "AccountPaid",
                "ClientAreaID",
                "ClientAreaName",
            )
            return {k: data.get(k) if k in ("ClientAreaID", "ClientAreaName") else data[k] for k in keys}

        with concurrent.futures.ThreadPoolExecutor(4) as pool:
            for item in pool.map(fetch, missing):
                n = item["OrderSN"]
                orders[n] = item
                db.execute("insert or replace into detail_due values (?,?)", (n, now + 86400))
                db.execute("insert or replace into detail values (?,?,?)", (n, versions[n], json.dumps(item)))
        db.commit()

        def compact(rows):
            return {
                k: {
                    f: v[f]
                    for f in ("OrdersNum", "Amount", "ReceiptsDate", "CreateDate", "TypeId", "UpdateDate")
                }
                for k, v in rows.items()
            }

        return dict(
            format_version=3,
            orders={n: v for n, v in orders.items() if v["OrderStatus"] != "cancelled"},
            closed_with_receipts={n: v for n, v in orders.items() if v["OrderStatus"] == "cancelled"},
            cancelled_receipts=len(cancelled),
            confirmed=compact(confirmed),
            pending=compact(pending),
            total=len(listed),
        )


def version(row, receipts):
    fields = [
        row["OrderStatus"],
        row["OrderUpdateTime"],
        str(row["OrderTotal"]),
        row["PayStatus"],
        sorted(receipts),
    ]
    return hashlib.sha256(json.dumps(fields).encode()).hexdigest()
