import sys
import unittest
from pathlib import Path
from importlib.util import find_spec

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/resources/ocr"))
from storefront import Word, decide, matches_layout, read_emblem


class StorefrontNameTest(unittest.TestCase):
    def test_branch_may_be_absent_or_separately_printed_but_cannot_contradict_sign(self):
        name = "张三台球俱乐部（万达店）"
        sign = [("张三台球俱乐部", .99, 100)]
        self.assertEqual(decide(name, sign)[0], "MATCH")
        self.assertEqual(decide(name, sign + [("万达店", .99, 85)])[0], "MATCH")
        self.assertNotEqual(decide(name, sign + [("西湖店", .99, 30)])[0], "MATCH")
        self.assertNotEqual(decide(name, [("张三台球俱乐部（西湖店）", .99, 100)])[0], "MATCH")

    def test_exact_brand_with_billiard_suffix_or_separate_welcome_notice(self):
        def result(name, sign, *others):
            return decide(name, [(sign, .99, 100), *others])[0]
        self.assertEqual(result("一杆清台球", "一杆清台球俱乐部", ("欢迎光临", .99, 96)), "MATCH")
        self.assertEqual(result("酷点桌球", "酷点桌球", (">>>>", .99, 116)), "MATCH")
        self.assertNotEqual(result("酷点桌球", "酷点桌球", ("7", .99, 116)), "MATCH")
        for sign in ("一杆青台球厅", "一杆清7台球厅", "一杆清棋牌", "一杆清台球（西湖店）"):
            self.assertNotEqual(result("一杆清台球", sign), "MATCH")
        self.assertNotEqual(result("一杆清台球（东门店）", "一杆清台球厅"), "MATCH")
        self.assertNotEqual(result("一杆清台球", "一杆清台球厅", ("别家台球", .99, 90)), "MATCH")

    def test_partial_fascia_read_requires_independent_full_and_short_names(self):
        name = "金力台球俱乐部"
        full = (name, .99, 20)
        short = ("金力台球", .99, 28)
        main = ("金力台球便乐售", .71, 100)
        self.assertEqual(decide(name, [main, full, short])[0], "MATCH")
        for lines in ([main, full], [main, short], [("金力台球欢乐店", .82, 100), full, short],
                      [main, full, short, ("其他门店", .98, 90)]):
            self.assertNotEqual(decide(name, lines)[0], "MATCH")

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

    def test_stylized_brand_requires_every_visible_glyph_and_independent_confirmation(self):
        words = [Word("星河", .99, 10, 30, 109, 86), Word("7", .99, 112, 44, 145, 73),
                 Word("站", .74, 149, 30, 201, 86), Word("棋牌", .99, 208, 33, 241, 55),
                 Word("台球", .99, 208, 58, 241, 80)]
        paper = lambda x, y: (222, 225, 233)
        for name in ("星河7站", "星河7站棋牌台球", "星河7站台球"):
            self.assertTrue(matches_layout(name, words, paper, lambda w: w == words[2]), name)
        self.assertFalse(matches_layout("星河7站", words, paper, lambda w: False))
        for name in ("星河9站", "星河站", "星河7", "7站", "星河7站便利店"):
            self.assertFalse(matches_layout(name, words, paper, lambda w: True), name)
        self.assertFalse(matches_layout("星河7站", words[:1]+words[2:], paper, lambda w: True))

    def test_aligned_letters_on_different_shops_do_not_form_a_name(self):
        words = [Word("春江", .99, 10, 20, 110, 70), Word("楼", .99, 135, 20, 188, 70)]
        plain = lambda x, y: (222, 222, 222)
        def two_fascias(x, y):
            if x > 123 and 20 <= y <= 70:
                return (52, 52, 52)
            return plain(x, y)
        self.assertTrue(matches_layout("春江楼", words, plain, lambda w: False))
        self.assertFalse(matches_layout("春江楼", words, two_fascias, lambda w: True))
        self.assertTrue(matches_layout("春江楼", [w.transposed() for w in words], plain, lambda w: False))

    def test_reread_cannot_override_generic_names_or_conflicting_branches(self):
        self.assertEqual(decide("棋牌", [("棋牌", .99, 80)], lambda _: True)[0], "INVALID_NAME")
        sign = [("星河7站", .99, 80), ("育才店", .99, 44)]
        self.assertEqual(decide("星河7站（万达店）", sign, lambda _: True)[0], "MISMATCH")
        self.assertEqual(decide("星河站", [("星河站", .99, 80)], lambda _: False)[0], "UNREADABLE")

    @unittest.skipUnless(find_spec("cv2") and find_spec("PIL"), "requires the storefront OCR environment")
    def test_number_in_round_logo_needs_two_matching_reads(self):
        from PIL import Image, ImageDraw
        from types import SimpleNamespace
        band = Image.new("RGB", (500, 160), "white")
        ImageDraw.Draw(band).ellipse((205, 34, 295, 124), fill="black")
        def read_logo(answers):
            reads = iter(answers)
            def engine(_image, *, use_det, use_cls):
                if use_det:
                    return SimpleNamespace(txts=())
                text, score = next(reads)
                return SimpleNamespace(txts=(text,), scores=(score,))
            return read_emblem(band, engine, 100, 40)
        verified = read_logo([("7", .999), ("7", .999)])
        self.assertEqual([w.text for w in verified], ["7"])
        self.assertLess(verified[0].left, 350)
        self.assertGreater(verified[0].right, 350)
        self.assertFalse(read_logo([("7", .999), ("1", .999)]))
        self.assertFalse(read_logo([("7", .85)]))
        ImageDraw.Draw(band).ellipse((80, 34, 170, 124), fill="black")
        self.assertFalse(read_logo([]))
