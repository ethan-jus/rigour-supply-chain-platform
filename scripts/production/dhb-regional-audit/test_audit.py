import datetime as dt
import json
import unittest
from unittest.mock import Mock
from decimal import Decimal
from model import compare
from source import Source, version

DAY = "2026-12-12"
STAMP = dt.datetime(2026, 12, 8)
DOC = "DH.20261208.TEST01"


class AuditTest(unittest.TestCase):
    def setUp(self):
        self.order = dict(
            OrderDate=int(STAMP.replace(tzinfo=dt.timezone.utc).timestamp()),
            OrderStatus="finished",
            ClientAreaID="44",
            DiscountTotal="59.40",
            AccountPaid="0",
        )
        self.src = dict(orders={DOC: self.order}, confirmed={}, pending={}, total=1)
        self.data = dict(
            cities=[
                dict(department_id=10, department_path="[10,40,1]", city_name="深圳市", region_code="sub"),
                dict(department_id=40, department_path="[40,1]", city_name="深圳战区", region_code="root"),
            ],
            areas=[dict(source_area="44", department_id=10)],
            history=[],
            payments=[],
            cash=[],
            orders=[
                dict(
                    id=1,
                    order_no=DOC,
                    source_order_no=DOC,
                    source_system_code="DINGHUOBAO",
                    order_date=STAMP,
                    order_status_code="COMPLETED",
                    payable_amount=Decimal("59.40"),
                    deleted=0,
                    attribution=None,
                    performance_department=10,
                    region_code="sub",
                )
            ],
            board=[
                dict(
                    order_id=1,
                    performance_department_id=10,
                    order_date=STAMP,
                    order_status_code="COMPLETED",
                    payable_amount=Decimal("59.40"),
                    region_code="sub",
                    deleted=0,
                )
            ],
        )
        self.policy = dict(known=[])

    def result(self):
        return compare(self.src, self.data, self.policy, DAY)

    def test_unbound_city_reports_potential_impact_without_creating_a_binding(self):
        self.data["areas"] = []
        self.data["orders"] = []
        self.data["board"] = []
        self.order["ClientAreaName"] = "深圳市"
        result = self.result()
        issue = next(i for i in result["issues"] if i["kind"] == "来源归属")
        self.assertEqual((issue["no"], issue["amount"], issue["candidate_department_id"]), (DOC, 5940, 40))
        self.assertIn("深圳战区", issue["reason"])
        self.assertNotIn("44", result["bindings"])
        self.assertNotIn("action", issue)
        self.data["cities"].append(
            dict(department_id=81, department_path="[81,1]", city_name="深圳市", region_code="other")
        )
        issue = next(i for i in self.result()["issues"] if i["kind"] == "来源归属")
        self.assertNotIn("candidate_department_id", issue)

    def test_binding_survives_rename_and_rolls_child_to_parent(self):
        self.data["cities"][0]["city_name"] = "已改名"
        result = self.result()
        self.assertFalse(result["issues"])
        self.assertEqual(result["regions"]["本月"]["深圳战区"]["交易"], 5940)

    def test_missing_city_catalog_cannot_erase_both_sides_of_comparison(self):
        self.policy["departments"] = self.result()["departments"]
        self.policy["bindings"] = self.result()["bindings"]
        self.data["cities"] = []
        result = self.result()
        self.assertIn("部门绑定丢失", {i["kind"] for i in result["issues"]})
        self.assertIn("交易归零", {i["kind"] for i in result["issues"]})
        self.assertEqual(result["regions"]["本年"]["深圳战区"]["来源交易"], 5940)

    def test_cross_region_customer_does_not_move_order_or_replay(self):
        self.data["cities"].append(
            dict(department_id=81, department_path="[81,1]", city_name="西安战区", region_code="other")
        )
        self.data["areas"][0]["department_id"] = 81
        self.assertFalse(self.result()["issues"])
        self.data["orders"][0]["performance_department"] = None
        result = self.result()
        self.assertEqual(result["review_orders"], [DOC])
        self.assertFalse(result["issues"])
        self.assertEqual(result["regions"]["本月"]["深圳战区"]["来源交易"], 5940)
        self.data["orders"][0]["performance_department"] = 81
        issue = next(i for i in self.result()["issues"] if i["kind"] == "战区归属")
        self.assertEqual(issue["action"], "BI")

    def test_receipts_follow_payment_owner_separately_from_trade(self):
        self.data["cities"].append(
            dict(department_id=81, department_path="[81,1]", city_name="西安战区", region_code="other")
        )
        self.data["departments"] = [dict(department_id=82, department_path="[82,81,1]")]
        self.order["AccountPaid"] = "5.00"
        for i, status in enumerate(["CHECKED", "RECEIVED"], 1):
            ref = "FR." + str(i)
            self.src["confirmed" if i == 1 else "pending"][ref] = dict(
                OrdersNum=DOC, Amount="5.00", ReceiptsDate="2026-12-08", TypeId="Offline"
            )
            fields = dict(order_id=1, payment_no=ref, source_document_no=ref,
                          paid_amount=Decimal("5.00"), payment_status_code=status)
            self.data["payments"].append(dict(id=i, deleted=0, performance_department=82, **fields))
            self.data["cash"].append(dict(payment_id=i, reference_no=ref, region_code="other", performance_department_id=82,
                                          cash_at=STAMP, **fields))
        result = self.result()
        self.assertFalse(result["issues"])
        self.assertEqual(result["regions"]["本月"]["西安战区"]["来源已确认"], 500)
        self.assertEqual(result["regions"]["本月"]["西安战区"]["来源待确认"], 500)
        missing = self.data["cash"].pop(0)
        result = self.result()
        self.assertEqual(result["regions"]["本月"]["西安战区"]["已确认差"], -500)
        self.assertIn("看板缺回款", {i["kind"] for i in result["issues"]})
        self.data["cash"].insert(0, missing)
        self.data["cash"][0]["region_code"] = "sub"
        self.assertEqual(self.result()["issues"][0]["kind"], "回款归属")
        self.data["payments"][0]["performance_department"] = None
        self.assertEqual(self.result()["review_payments"], ["FR.1"])

    def test_confirmed_reversals_preserve_face_value_and_only_net_matched_cash(self):
        self.order["AccountPaid"] = "5.00"
        for i, net in enumerate(["5.00", "0.00"], 1):
            ref, red = f"FR.{i}", f"RED.{i}"
            for key, value, kind in [(ref, Decimal(net)+3, "Offline"), (red, 3, "Refund_Red_Reversal")]:
                self.src["confirmed"][key] = dict(OrdersNum=DOC, Amount=str(value), ReceiptsDate=DAY, TypeId=kind)
            fields = dict(order_id=1, payment_no=ref, source_document_no=ref, paid_amount=Decimal(net),
                          payment_status_code="CHECKED")
            self.data["payments"].append(dict(id=i, deleted=0, performance_department=10,
                                             reversals=json.dumps({red: "3.00"}), **fields))
            self.data["cash"].append(dict(payment_id=i, reference_no=ref, region_code="sub", performance_department_id=10,
                                          cash_at=dt.datetime(2026, 12, 12), **fields))
        result = self.result()
        self.assertFalse(result["issues"])
        totals = result["regions"]["本月"]["深圳战区"]
        self.assertEqual(totals["来源已确认"], 500)
        self.assertEqual(totals["来源当期已确认凭证票面"], 1100)
        self.src["confirmed"]["RED.1"]["Amount"] = "4"
        self.assertIn("退款红冲", {issue["kind"] for issue in self.result()["issues"]})

    def test_same_region_department_mismatch_only_refreshes_bi(self):
        self.data["board"][0]["performance_department_id"] = 40
        result = self.result()
        self.assertEqual([(i["kind"], i["action"]) for i in result["issues"]], [("成交部门", "BI")])

    def test_historical_void_only_locates_source_after_exact_review(self):
        self.order["AccountPaid"] = "4.00"
        self.src["confirmed"]["FR.1"] = dict(
            OrdersNum=DOC, Amount="5.00", TypeId="Offline", ReceiptsDate="2026-12-08"
        )
        self.data["payments"] = [dict(deleted=1, source_document_no="FR.1", archived_department=10)]
        self.policy["voucher_frames"] = {"FR.1": dict(
            order=DOC, amount=500, type="Offline", day="2026-12-08", ledger_day="2026-12-08",
            allocations=[], reason="核定作废",
        )}
        result = self.result()["regions"]["本月"]["深圳战区"]
        self.assertEqual((result["来源已确认"], result["已确认"]), (400, 0))
        self.src["confirmed"]["FR.1"]["Amount"] = "5.01"
        self.assertEqual(self.result()["regions"]["本月"]["深圳战区"]["来源已确认"], 0)

    def test_status_lag_keeps_source_and_actual_in_same_payment_department(self):
        self.order["AccountPaid"] = "4.00"
        self.src["confirmed"]["FR.1"] = dict(
            OrdersNum=DOC, Amount="5.00", TypeId="Offline", ReceiptsDate="2026-12-08"
        )
        fields = dict(order_id=1, payment_no="P1", source_document_no="FR.1",
                      paid_amount=Decimal("5.00"), payment_status_code="RECEIVED")
        self.data["payments"] = [dict(id=1, deleted=0, performance_department=10, **fields)]
        self.data["cash"] = [dict(payment_id=1, reference_no="FR.1", cash_at=STAMP,
                                  performance_department_id=10, region_code="sub", **fields)]
        result = self.result()["regions"]["本月"]["深圳战区"]
        self.assertEqual((result["已确认差"], result["待确认差"]), (-400, 500))

    def test_identical_department_names_stay_separate(self):
        self.data["cities"].append(
            dict(department_id=81, department_path="[81,1]", city_name="深圳战区", region_code="other")
        )
        self.data["board"][0]["region_code"] = "other"
        self.data["areas"][0]["area_code"] = "area-44"
        result = self.result()
        self.assertIn("战区归属", {i["kind"] for i in result["issues"]})
        self.assertEqual(result["regions"]["本年"]["深圳战区（部门 81）"]["交易"], 5940)
        self.assertEqual(result["regions"]["本年"]["深圳战区（部门 40）"]["交易"], 0)

    def test_missing_fact_and_unexpected_zero(self):
        self.data["board"] = []
        issues = self.result()["issues"]
        self.assertEqual({i["kind"] for i in issues}, {"交易归零", "看板订单"})
        self.assertTrue(all(i["action"] == "BI" for i in issues))

    def test_no_bulk_false_zero_for_pending_orders(self):
        self.order["OrderStatus"] = "pending"
        for x in (self.data["board"][0], self.data["orders"][0]):
            x["order_status_code"] = "DRAFT"
        result = self.result()
        self.assertFalse(result["issues"])
        self.assertEqual((result["draft_amount"], result["draft_orders"]), (5940, 1))

    def test_historical_protection_matches_both_amounts_and_order(self):
        self.order["DiscountTotal"] = "60.00"
        self.policy["known"] = [
            dict(
                no=DOC,
                kind="订单",
                expected=6000,
                actual=5940,
                department_id=40,
                order=DOC,
                reason="核定金额",
            )
        ]
        self.assertTrue(self.result()["issues"][0]["known"])
        self.order["DiscountTotal"] = "61.00"
        self.assertFalse(self.result()["issues"][0].get("known"))

    def test_absent_pending_receipt_and_confirmed_amount_independent(self):
        self.order["AccountPaid"] = "5.00"
        self.src["pending"] = {"FR.1": dict(OrdersNum=DOC, Amount="5.00", ReceiptsDate=DAY)}
        self.assertEqual(
            {i["kind"] for i in self.result()["issues"]}, {"已确认到账", "待确认到账", "已确认跨期归属"}
        )

    def test_previous_net_adjustment_is_not_carried_into_month(self):
        self.order["AccountPaid"] = "4.00"
        self.src["confirmed"] = {
            "FR.1": dict(OrdersNum=DOC, Amount="5.00", ReceiptsDate="2026-11-30", TypeId="Offline")
        }
        result = self.result()
        self.assertEqual(result["regions"]["本月"]["来源无明确战区"]["来源已确认"], 0)
        self.assertEqual(result["regions"]["本年"]["来源无明确战区"]["来源已确认"], 400)

    def test_same_value_wrong_receipt_allocation_is_detected(self):
        self.order["AccountPaid"] = "5.00"
        self.src["confirmed"] = {
            "FR.1": dict(OrdersNum=DOC, Amount="5.00", ReceiptsDate="2026-12-08", TypeId="Offline")
        }
        self.data["cash"] = [
            dict(
                payment_id=7,
                order_id=2,
                reference_no="FR.1",
                payment_no="P1",
                region_code="sub",
                cash_at=STAMP,
                paid_amount=Decimal("5.00"),
                payment_status_code="CHECKED",
                source_document_no="FR.1",
            )
        ]
        result = self.result()
        item = next(i for i in result["issues"] if i["kind"] == "确认凭证")
        self.assertEqual(item["no"], "FR.1")
        self.assertEqual(item["expected"], item["actual"])
        self.assertNotIn("action", item)

    def test_receipt_change_invalidates_unchanged_order_detail(self):
        row = dict(OrderStatus="finished", OrderUpdateTime=DAY, OrderTotal=50, PayStatus="paid")
        self.assertNotEqual(version(row, []), version(row, [("FR.2", DAY, "50", "Offline", False, False)]))

    def test_reject_short_or_duplicate_source_page(self):
        source = object.__new__(Source)
        source.token = "test"
        for records in ([], [{"no": "A"}, {"no": "A"}]):
            source.call = Mock(return_value=dict(rTotal=2, rData=records))
            with self.assertRaises(ValueError):
                source.pages("orders", "no")


class EventTest(unittest.TestCase):
    def test_alert_only_on_change_and_reopens_after_recurrence(self):
        import tempfile
        from pathlib import Path
        from unittest.mock import patch
        import worker

        with tempfile.TemporaryDirectory() as tmp, patch.object(worker, "STATE", Path(tmp)):
            db = worker.dbstate()
            item = dict(no=DOC, kind="业务订单", reason="有效业务单缺失", expected=5940)
            worker.events(db, "batch-1", [item])
            worker.events(db, "batch-2", [item])
            worker.events(db, "batch-3", [])
            worker.events(db, "batch-4", [item])
            self.assertEqual(
                [r[0] for r in db.execute("select job from events order by id")],
                ["batch-1", "batch-3", "batch-4"],
            )
            db.close()
