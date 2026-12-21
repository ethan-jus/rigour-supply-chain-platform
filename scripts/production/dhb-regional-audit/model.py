"""Reconcile DHB documents against a consistent business and BI snapshot, in cents."""

from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import json

CN = timezone(timedelta(hours=8))
UNKNOWN = "来源无明确战区"
INACTIVE = {"DRAFT", "CANCELLED", "DELETED"}


def cents(value):
    return int((Decimal(str(value)) * 100).to_integral_exact())


def business_day(value):
    return value.replace(tzinfo=timezone.utc).astimezone(CN).date().isoformat()


def compare(src, data, policy, today):
    cities = {row["department_id"]: row for row in data["cities"]}

    def root(dep):
        if dep not in cities:
            return UNKNOWN
        path = json.loads(cities[dep]["department_path"])
        return next(i for i in reversed(path) if i in cities)

    regions = {v["region_code"]: root(i) for i, v in cities.items()}
    parent_ids = set(regions.values())
    names = Counter(cities[i]["city_name"] for i in parent_ids)
    labels = {
        i: (
            cities[i]["city_name"]
            if names[cities[i]["city_name"]] == 1
            else f"{cities[i]['city_name']}（部门 {i}）"
        )
        for i in parent_ids
    }
    labels[UNKNOWN] = UNKNOWN
    bindings = defaultdict(set)
    for row in data["areas"]:
        if row["department_id"] in cities:
            bindings[row["source_area"]].add(root(row["department_id"]))

    previous = policy.get("bindings", {})
    reference = dict(previous)
    for src_id, deps in bindings.items():
        if len(deps) == 1:
            dep = next(iter(deps))
            reference[src_id] = [dep, labels[dep]]
    for dep, name in reference.values():
        if dep not in labels:
            labels[dep] = name if name not in labels.values() else f"{name}（部门 {dep}）"

    # 保存员工部门层级，组织维表异常时仍可检测交易归零。客户地区只用于检查地区绑定。
    departments = dict(policy.get("departments", {}))
    for dep in cities:
        parent = root(dep)
        departments[str(dep)] = [parent, labels[parent]]
    for row in data.get("departments", []):
        path = json.loads(row["department_path"])
        parent = next((i for i in reversed(path) if i in cities), None)
        if parent is not None:
            departments[str(row["department_id"])] = [parent, labels[parent]]
    for dep, name in departments.values():
        labels.setdefault(dep, name)

    def performance(row, previous_region):
        dep = row.get("performance_department") if row else None
        if dep is None:
            return previous_region
        return departments.get(str(dep), [UNKNOWN])[0]

    def area(order):
        source_id = str(order["ClientAreaID"])
        candidates = bindings[source_id]
        if not candidates and source_id in previous:
            return previous[source_id][0]
        return next(iter(candidates)) if len(candidates) == 1 else UNKNOWN

    by_id = {x["id"]: x for x in data["orders"]}
    linked = defaultdict(set)
    historical = set()
    for row in by_id.values():
        if row["source_system_code"] == "DINGHUOBAO":
            linked[row["source_order_no"]].add(row["id"])
    for row in data["history"]:
        if row["state"] != "NEW":
            historical.add(row["source_no"])
        if row["order_id"] in by_id:
            linked[row["source_no"]].add(row["order_id"])
    board = {r["order_id"]: r for r in data["board"] if not r["deleted"]}
    confirmed = Counter()
    pending = defaultdict(Counter)
    pending_dates = defaultdict(set)
    payment_parts = defaultdict(Counter)
    review_orders = []
    review_payments = []
    allocations = defaultdict(list)
    stats = defaultdict(lambda: defaultdict(Counter))
    periods = {"全部": "", "本年": today[:4] + "-01-01", "本月": today[:7] + "-01"}
    issues = []
    allowed = {(r["no"], r["kind"]): r for r in policy["known"]}
    if policy.get("period_from"):
        periods["对账起始日至今"] = policy["period_from"]

    def receipt_day(v):
        day = v["ReceiptsDate"]
        return day if day < "2026-09-04" else str(v.get("CreateDate") or day)[:10]

    def total(metric, region, day, amount):
        for name, start in periods.items():
            if start <= day <= today:
                stats[name][region][metric] += amount

    def issue(no, kind, reason, expected=None, actual=None, region=None, order=None, action=None):
        entry = dict(
            no=no,
            kind=kind,
            reason=reason,
            expected=expected,
            actual=actual,
            region=labels.get(region),
            department_id=region,
        )
        rule = allowed.get((no, kind))
        if rule and (expected, actual, region, order) == (
            rule["expected"],
            rule["actual"],
            rule["department_id"],
            rule["order"],
        ):
            entry.update(known=True, reason=rule["reason"])
        elif action:
            entry["action"] = action
        issues.append(entry)

    recorded = {r["id"]: r for r in data["payments"] if not r["deleted"]}
    projected = {r["payment_id"]: r for r in data["cash"]}
    for ident, row in recorded.items():
        fact = projected.get(ident)
        ref = (fact and fact["reference_no"]) or row["source_document_no"]
        retained = regions.get(fact["region_code"], UNKNOWN) if fact else UNKNOWN
        dep = performance(row, retained)
        payment_parts[ref, row["payment_status_code"]][dep] += cents(row["paid_amount"])
        if row.get("performance_department") is None:
            review_payments.append(row["payment_no"])
        if not fact:
            issue(ref or row["payment_no"], "看板缺回款", "业务回款未进入看板", action="BI")
        elif dep != UNKNOWN and dep != retained:
            issue(ref or row["payment_no"], "回款归属", "看板与回款时员工部门不一致",
                  dep, retained, dep, action="BI")
        elif row.get("performance_department") is not None and (
            row["performance_department"] != fact["performance_department_id"]
        ):
            issue(ref or row["payment_no"], "回款部门", "回款员工部门 ID 与看板不一致",
                  row["performance_department"], fact["performance_department_id"], dep, action="BI")
    for row in data["cash"]:
        original = recorded.get(row["payment_id"])
        if not original or (
            original["order_id"],
            original["paid_amount"],
            original["payment_status_code"],
        ) != (row["order_id"], row["paid_amount"], row["payment_status_code"]):
            issue(
                row["reference_no"] or row["payment_no"],
                "看板回款",
                "业务回款与看板金额、确认状态或订单不同",
                action="BI",
            )
        ident, ref = row["order_id"], row["reference_no"]
        r = regions.get(row["region_code"], UNKNOWN)
        day = business_day(row["cash_at"])
        amt = cents(row["paid_amount"])
        if row["payment_status_code"] == "CHECKED":
            confirmed[ident] += amt
            allocations[ref].append([by_id.get(ident, {}).get("order_no", str(ident)), day, amt])
            total("已确认", r, day, amt)
        elif row["payment_status_code"] == "RECEIVED":
            pending[ref][ident, r] += amt
            pending_dates[ref].add(day)
            total("待确认", r, day, amt)
        else:
            issue(ref or row["payment_no"], "回款状态", "看板回款未找到可识别的确认状态")

    matched, source_ids = {}, {}
    ar, drafts, draft_count = 0, 0, 0
    for no, order in src["orders"].items():
        expected, paid = cents(order["DiscountTotal"]), cents(order["AccountPaid"])
        day = datetime.fromtimestamp(int(order["OrderDate"]), CN).date().isoformat()
        active = [
            by_id[i]
            for i in linked[no]
            if not by_id[i]["deleted"] and by_id[i]["order_status_code"] not in {"DELETED", "CANCELLED"}
        ]
        x = active[0] if len(active) == 1 else None
        actual_order = x["order_no"] if x else None
        replay = (
            "SALES_ORDER"
            if day >= "2026-09-04"
            and no not in historical
            and ((not x and not linked[no]) or (x and x["attribution"] != "FROZEN"))
            else None
        )
        is_draft = order["OrderStatus"] == "pending"
        fact = board.get(x["id"]) if x else None
        retained = regions.get(fact["region_code"], UNKNOWN) if fact else UNKNOWN
        region = performance(x, retained)
        if x and not is_draft and (x.get("performance_department") is None or region == UNKNOWN):
            review_orders.append(no)
        ar += expected
        if is_draft:
            drafts += expected
            draft_count += 1
        else:
            total("来源交易", region, business_day(x["order_date"]) if x else day, expected)
        missing_binding = str(order["ClientAreaID"]) in previous and not bindings[str(order["ClientAreaID"])]
        if missing_binding and not is_draft and (expected or paid):
            issue(
                no, "部门绑定丢失", "本轮缺少上次确认的地区与部门 ID 绑定", region, None, region, action="BI"
            )
        if area(order) == UNKNOWN and expected and not is_draft:
            # 同名只能提示核对方向，不能写入绑定或用于自动补偿。
            name = (order.get("ClientAreaName") or "").strip()
            candidates = [i for i, city in cities.items() if name and city["city_name"] == name]
            reason = f"原单地区 {name}（ID {order['ClientAreaID']}）未唯一绑定战区部门 ID"
            candidate = None
            if not bindings[str(order["ClientAreaID"])] and len(candidates) == 1:
                candidate = root(candidates[0])
                reason += f"，请核对{labels[candidate]}下的部门 {candidates[0]}"
            issue(
                no,
                "来源归属",
                reason,
                str(order["ClientAreaID"]),
                None,
                region,
                actual_order,
            )
            issues[-1]["amount"] = expected
            if candidate is not None:
                issues[-1]["candidate_department_id"] = candidate
        if not x:
            old = [by_id[i] for i in linked[no]]
            closed = policy.get("closed_zero", {}).get(no)
            if (
                closed
                and not expected
                and not paid
                and len(old) == 1
                and [
                    order["OrderStatus"],
                    old[0]["order_no"],
                    old[0]["order_status_code"],
                    cents(old[0]["payable_amount"]),
                    int(old[0]["deleted"]),
                ]
                == closed
            ):
                issues.append(
                    dict(
                        no=no,
                        kind="历史零元单",
                        reason="来源折后金额和已收均为零，保留系统已取消原单",
                        known=True,
                    )
                )
            elif expected or paid or len(active) > 1 or no not in historical:
                issue(
                    no,
                    "业务订单",
                    "有效业务单缺失" if not active else "同一来源对应多张有效业务单",
                    expected,
                    None,
                    region,
                    action=replay if not active else None,
                )
        else:
            ident = x["id"]
            if ident in source_ids:
                issue(no, "重复关联", "同一业务单也匹配到 " + source_ids[ident])
            source_ids[ident] = no
            matched[no] = ident
            actual = cents(x["payable_amount"])
            if actual != expected:
                issue(no, "订单", "来源折后应收与业务订单金额不同", expected, actual, region, actual_order)
            if is_draft != (x["order_status_code"] == "DRAFT"):
                issue(
                    no,
                    "审核状态",
                    "来源审核状态与业务单不一致",
                    order["OrderStatus"],
                    x["order_status_code"],
                    region,
                    actual_order,
                    replay,
                )
            if not fact or (fact["order_status_code"], fact["payable_amount"], fact["order_date"]) != (
                x["order_status_code"],
                x["payable_amount"],
                x["order_date"],
            ):
                issue(no, "看板订单", "业务订单与看板的记录、金额、日期或状态不一致", action="BI")
            if fact and not is_draft and expected and region != UNKNOWN and retained != region:
                issue(no, "战区归属", "看板与成交时员工部门不一致",
                      region, retained, region, actual_order, "BI")
            elif fact and not is_draft and x.get("performance_department") is not None and (
                x["performance_department"] != fact["performance_department_id"]
            ):
                issue(no, "成交部门", "成交员工部门 ID 与看板不一致",
                      x["performance_department"], fact["performance_department_id"], region, actual_order, "BI")
            if confirmed[ident] != paid:
                issue(
                    no,
                    "已确认到账",
                    "原单累计净已收与实际确认分配金额不同",
                    paid,
                    confirmed[ident],
                    region,
                    actual_order,
                )

    for ident, fact in board.items():
        if fact["order_status_code"] in INACTIVE:
            continue
        total(
            "交易",
            regions.get(fact["region_code"], UNKNOWN),
            business_day(fact["order_date"]),
            cents(fact["payable_amount"]),
        )
        if ident not in source_ids:
            x = by_id.get(ident, {})
            issue(
                x.get("source_order_no") or x.get("order_no") or str(ident),
                "额外有效单",
                "看板有效单未匹配本轮来源，需核对取消或独立业务来源",
            )
    all_refs = {r["source_document_no"] for r in data["payments"]}
    archived = defaultdict(set)
    for row in data["payments"]:
        if row["deleted"] and row.get("archived_department") in cities:
            archived[row["source_document_no"]].add(root(row["archived_department"]))

    def split(ref, status, amount):
        parts = payment_parts[ref, status]
        # 同一凭证的确认状态变更不改变员工部门，只比较归属，不改动实收状态。
        if not parts:
            parts = payment_parts[ref, "RECEIVED" if status == "CHECKED" else "CHECKED"]
        if parts and sum(parts.values()) == amount:
            return parts
        return {next(iter(parts)) if len(parts) == 1 else UNKNOWN: amount}

    # 仅采用已入账、绑定到此收款且在本批来源中能逐张确认的红冲。原凭证仍按票面汇总。
    reductions = {}
    for row in recorded.values():
        if not row.get("reversals"):
            continue
        ref = row["source_document_no"]
        original = src["confirmed"].get(ref)
        entries = json.loads(row["reversals"])
        delta = sum(cents(v) for v in entries.values())
        if (not original or not entries or matched.get(original["OrdersNum"]) != row["order_id"]
                or row["payment_status_code"] != "CHECKED"
                or cents(original["Amount"]) != cents(row["paid_amount"]) + delta
                or any(not (red := src["confirmed"].get(key)) or red["TypeId"] != "Refund_Red_Reversal"
                       or red["OrdersNum"] != original["OrdersNum"] or cents(red["Amount"]) != cents(value)
                       for key, value in entries.items())):
            issue(ref, "退款红冲", "已核销的红冲与本批来源或原收款不一致，请核对")
            continue
        reductions[ref] = delta

    flows = defaultdict(list)
    for ref, voucher in src["confirmed"].items():
        no, day = voucher["OrdersNum"], receipt_day(voucher)
        if voucher["TypeId"] == "Refund_Red_Reversal":
            continue
        gross = cents(voucher["Amount"])
        amount = gross - reductions.get(ref, 0)
        distribution = split(ref, "CHECKED", amount)
        region = next(iter(distribution)) if len(distribution) == 1 else UNKNOWN
        parts = sorted(allocations[ref])
        target = by_id[matched[no]]["order_no"] if no in matched else None
        frame = dict(
            order=no,
            amount=amount,
            type=voucher["TypeId"],
            day=voucher["ReceiptsDate"],
            ledger_day=day,
            allocations=parts,
        )
        rule = policy.get("voucher_frames", {}).get(ref, {})
        verified = rule and all(rule.get(k) == v for k, v in frame.items())
        # 仅对已核定且凭证未变的历史作废项沿用存档部门做来源对账，绝不计回系统实收。
        if verified and not parts and ref not in pending and len(archived[ref]) == 1:
            distribution = {next(iter(archived[ref])): amount}
        for dep, value in distribution.items():
            if value:
                flows[no].append((day, value, dep))
        face = split(ref, "CHECKED", gross) if ref in reductions else distribution
        for dep, value in face.items():
            total("来源当期已确认凭证票面", dep, day, value)
        if sum(a for _, _, a in parts) == amount and all(n == target and d == day for n, d, _ in parts):
            continue
        if verified:
            issues.append(dict(no=ref, kind="已核定收款分配", known=True, reason=rule["reason"], order=no))
        else:
            safe = (
                not parts
                and ref not in all_refs
                and no in matched
                and no not in historical
                and no >= "DH.20260904"
                and day >= "2026-09-04"
            )
            issue(
                ref,
                "确认凭证",
                "确认凭证缺失或金额、到账日期、关联订单有差异，来源订单 " + no,
                amount,
                sum(a for _, _, a in parts),
                region,
                action="RECEIPT" if safe else None,
            )
            issues[-1].update(source_day=day, allocations=parts)
    # Attribute a net adjustment to a period only when all its receipts sit on that side.
    # Mixed periods retain the amount and order number requiring financial confirmation.
    for no, order in src["orders"].items():
        paid = cents(order["AccountPaid"])
        entries = flows[no]
        deps = {dep for _, _, dep in entries}
        region = next(iter(deps)) if len(deps) == 1 else UNKNOWN
        adjustment = paid - sum(v for _, v, _ in entries)
        dates = [day for day, _, _ in entries]
        for day, value, dep in entries:
            total("来源已确认", dep, day, value)
        for label, start in periods.items():
            z = stats[label][region]
            if not adjustment:
                continue
            if not start or dates and min(dates) >= start and max(dates) <= today:
                z["来源已确认"] += adjustment
            elif not dates or min(dates) < start <= max(dates):
                z["已确认跨期待核"] += adjustment
                issue(
                    no,
                    "已确认跨期归属",
                    label + "内原单净已收调整无法按凭证唯一分配",
                    paid,
                    paid - adjustment,
                    region,
                )
    for ref, voucher in src["pending"].items():
        no = voucher["OrdersNum"]
        expected = cents(voucher["Amount"])
        distribution = split(ref, "RECEIVED", expected)
        region = next(iter(distribution)) if len(distribution) == 1 else UNKNOWN
        for dep, value in distribution.items():
            total("来源待确认", dep, receipt_day(voucher), value)
        actual = pending.pop(ref, Counter())
        safe = (
            not actual
            and ref not in all_refs
            and no in matched
            and no not in historical
            and not any(matched[no] == oid for values in pending.values() for oid, _ in values)
        )
        if actual != Counter({(matched.get(no), dep): v for dep, v in distribution.items()}) or (
            expected and pending_dates[ref] != {receipt_day(voucher)}
        ):
            issue(
                ref,
                "待确认到账",
                "待确认凭证金额、到账日期、订单或战区不一致，关联订单 " + no,
                expected,
                sum(actual.values()),
                region,
                action="RECEIPT" if safe and no >= "DH.20260904" else None,
            )
    for ref, amounts in pending.items():
        issue(ref, "额外待确认", "系统待确认分配在来源待确认凭证中未找到", 0, sum(amounts.values()))
    for period, rows in stats.items():
        for region, values in rows.items():
            values["交易差"] = values["交易"] - values["来源交易"]
            values["已确认差"] = values["已确认"] - values["来源已确认"]
            values["待确认差"] = values["待确认"] - values["来源待确认"]
            if values["来源交易"] > 0 and values["交易"] == 0 and region != UNKNOWN:
                issue(
                    str(region),
                    "交易归零",
                    period + "来源有有效交易，看板交易额为零；受影响单号见同轮订单差异",
                    values["来源交易"],
                    0,
                    region,
                    action="BI",
                )
    return dict(
        as_of=today,
        total_orders=src["total"],
        receivable=ar,
        draft_amount=drafts,
        draft_orders=draft_count,
        regions={period: {labels[r]: values for r, values in rows.items()} for period, rows in stats.items()},
        bindings=reference,
        departments=departments,
        review_orders=review_orders,
        review_payments=review_payments,
        department_ids={label: i for i, label in labels.items() if i != UNKNOWN},
        receipt_count=len(src["pending"]) + len(src["confirmed"]) + src.get("cancelled_receipts", 0),
        issues=issues,
    )
