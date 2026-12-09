import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/resources/ocr"))
from storefront import decide


class StorefrontNameTest(unittest.TestCase):
    def test_branch_may_be_absent_or_separately_printed_but_cannot_contradict_sign(self):
        name = "张三台球俱乐部（万达店）"
        sign = [("张三台球俱乐部", .99, 100)]
        self.assertEqual(decide(name, sign)[0], "MATCH")
        self.assertEqual(decide(name, sign + [("万达店", .99, 85)])[0], "MATCH")
        self.assertNotEqual(decide(name, sign + [("西湖店", .99, 30)])[0], "MATCH")
        self.assertNotEqual(decide(name, [("张三台球俱乐部（西湖店）", .99, 100)])[0], "MATCH")

    def test_unclear_or_generic_signs_return_actionable_messages(self):
        for lines in [[], [("张三台球俱乐部", .83, 90)],
                      [("张三台球俱乐部", .99, 100), ("李四台球俱乐部", .99, 88)]]:
            decision, message = decide("张三台球俱乐部", lines)
            self.assertEqual(decision, "UNREADABLE")
            self.assertIn("重新拍摄", message)
        self.assertEqual(decide("台球俱乐部", [("台球俱乐部", .99, 90)])[0], "INVALID_NAME")

    def test_service_notice_and_real_branch_conflict_are_distinct(self):
        name = "张三台球俱乐部（万达店）"
        sign = [("张三台球俱乐部", .99, 100)]
        self.assertEqual(decide(name, sign + [("欢迎光临本店", .99, 22)])[0], "MATCH")
        self.assertEqual(decide(name, sign + [("西湖店", .99, 22)])[0], "MISMATCH")
        self.assertEqual(decide(name, sign + [("西湖本店", .99, 22)])[0], "MISMATCH")
        for name in ("张三台球俱乐部（万达店）（万达店）", "张三台球俱乐部）（万达店"):
            self.assertEqual(decide(name, sign)[0], "INVALID_NAME")
        self.assertNotEqual(decide("张三台球俱乐部（李四台球馆）", sign)[0], "MATCH")
