"""Check the submitted name against readable, prominent storefront signage before admission."""
import json
import os
import re
import sys
import unicodedata
from difflib import SequenceMatcher
from typing import NamedTuple

BRANCH = re.compile(r"\(([^()]{1,20}(?:店|馆))\)$")
INDUSTRY = re.compile(r"(?:棋牌台球|台球棋牌|棋牌|台球俱乐部|台球会所|台球厅|台球馆|台球室|台球|俱乐部|运动馆|体育用品店|体育用品|便利店|球房|球馆)$")
# Common service messages are not separate branch labels.
SHOP_NOTICE = re.compile(r"(?:欢迎(?:光临|来到)(?:本店)?|(?:欢迎|请)?(?:到店|进店)(?:消费|咨询|体验)?|本店)$")
UNCLEAR = ("UNREADABLE", "照片无法辨别门店名称，请正面重新拍摄，确保完整招牌入镜、文字清晰。")


def normalized(text):
    return "".join(unicodedata.normalize("NFKC", text).casefold().split())


class Word(NamedTuple):
    text: str
    score: float
    left: float
    top: float
    right: float
    bottom: float

    @property
    def height(self):
        return self.bottom - self.top

    def transposed(self):
        return Word(self.text, self.score, self.top, self.left, self.bottom, self.right)


def same_panel(a, b, pixel):
    # A shop boundary may fall in a small gap between perfectly aligned letters.
    # Look for a continuous strip of sign material above or below their strokes.
    margin = .12 * min(a.height, b.height)
    left, right = a.right - margin, b.left + margin
    if b.left - a.right > 2 * margin:
        # A continuous seam through the lettering band separates adjacent shop fascias,
        # even when the wall above them has the same color.
        top, bottom = max(a.top, b.top), min(a.bottom, b.bottom)
        step = max(1, margin / 3)
        for i in range(1, max(1, int((right-left)/step))):
            x = left + i*step
            contrasts = 0
            for j in range(1, 8):
                y = top + (bottom-top)*j/8
                contrasts += max(abs(u-v) for u,v in zip(pixel(x-step,y),pixel(x+step,y))) > 75
            if contrasts >= 6:
                return False
    for edge, direction in ((min(a.top, b.top), -1), (max(a.bottom, b.bottom), 1)):
        for offset in (.2, .8):
            y = edge + direction * margin * offset
            colors = [pixel(left + (right-left)*i/4, y) for i in range(5)]
            if max(max(channel)-min(channel) for channel in zip(*colors)) <= 60:
                return True
    return False


def neighbors(a, b, pixel):
    size = min(a.height, b.height)
    gap = b.left - a.right
    return (b.left > a.left and size >= .32 * max(a.height, b.height)
            and -.28 * size <= gap <= .85 * size
            and abs((a.top+a.bottom) - (b.top+b.bottom)) <= 1.22 * size
            and same_panel(a, b, pixel))


def category_on_sign(wanted, run, words, pixel):
    # Small service labels are often stacked next to the brand, or below it.
    first, last = run[0], run[-1]
    top, bottom = min(w.top for w in run), max(w.bottom for w in run)
    height = bottom - top
    labels = []
    for w in words:
        if w.score < .92 or not INDUSTRY.fullmatch(w.text) or w in run:
            continue
        beside = (last.right-.1*height <= w.left <= last.right+.65*height
                  and top-.2*height <= (w.top+w.bottom)/2 <= bottom+.2*height
                  and same_panel(last, w, pixel))
        below = (bottom-.1*height <= w.top <= bottom+.55*height
                 and any(a.left <= (w.left+w.right)/2 <= a.right
                         and same_panel(a.transposed(), w.transposed(), lambda x,y: pixel(y,x)) for a in run))
        if beside or below:
            labels.append(w)
    if any(w.text == wanted for w in labels):
        return True
    return any(a.text+b.text == wanted and (neighbors(a,b,pixel)
               or neighbors(a.transposed(),b.transposed(),lambda x,y: pixel(y,x)))
               for a in labels for b in labels if a != b)


def matches_layout(target, words, pixel, confirm):
    suffix = INDUSTRY.search(target)
    candidates = [(target, "")]
    if suffix and suffix.start() >= 2:
        candidates.insert(0, (target[:suffix.start()], suffix.group()))
    largest = max((min(w.right-w.left,w.height) for w in words), default=0)
    for vertical in (False, True):
        row = [w.transposed() for w in words] if vertical else words
        color = (lambda x,y: pixel(y,x)) if vertical else pixel
        found = []
        for brand, industry in candidates:
            for first in row:
                if not brand.startswith(first.text) or first.score < .50:
                    continue
                run = [first]
                remaining = brand[len(first.text):]
                while remaining:
                    adjacent = [w for w in row if neighbors(run[-1], w, color)]
                    if not adjacent:
                        break
                    nxt = min(adjacent, key=lambda w: w.left)
                    if not remaining.startswith(nxt.text):
                        break
                    run.append(nxt)
                    remaining = remaining[len(nxt.text):]
                if remaining or (len(run) == 1 and not industry):
                    continue
                height = max(w.height for w in run)
                if height < .55 * largest:
                    continue
                # A prefix or suffix of a longer brand cannot verify a submission.
                if any(w not in run and not (w.height < .7*height and INDUSTRY.fullmatch(w.text))
                       and (neighbors(w, first, color) or neighbors(run[-1], w, color)) for w in row):
                    continue
                if industry and not category_on_sign(industry, run, row, color):
                    continue
                original = tuple(w.transposed() for w in run) if vertical else tuple(run)
                # An attached category can be read either as the last word or a side label.
                if not any(original[:len(other)] == other or other[:len(original)] == original for other in found):
                    found.append(original)
        if len(found) == 1:
            weak = [w for w in found[0] if w.score < .94]
            if not weak or (len(weak) == 1 and weak[0].score >= .50 and confirm(weak[0])):
                return True
    return False


def read_words(result, left=0, top=0):
    if not result.txts:
        return []
    words = []
    for text, score, box in zip(result.txts, result.scores, result.boxes):
        (x, y), (r, b) = box.min(axis=0), box.max(axis=0)
        token = normalized(text)
        if token and r > x and b > y:
            words.append(Word(token, score, left + float(x), top + float(y), left + float(r), top + float(b)))
    return words


def read_emblem(band, engine, left, top):
    # A circular badge may hide its printed number from the line detector. Read the
    # inside twice at different insets before accepting the digit as visible evidence.
    import cv2
    import numpy as np
    scale = min(1, 900 / band.width)
    gray = np.asarray(band.convert("L").resize((round(band.width*scale), max(1, round(band.height*scale)))))
    outlines, _ = cv2.findContours(cv2.Canny(gray, 60, 140), cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
    badges = []
    for outline in outlines:
        x, y, width, height = cv2.boundingRect(outline)
        if (min(width, height) < max(12, .18*gray.shape[0]) or not .65 < width/height < 1.45
                or x < .1*gray.shape[1] or x+width > .9*gray.shape[1]):
            continue
        perimeter = cv2.arcLength(outline, True)
        if not perimeter or 4*np.pi*cv2.contourArea(outline)/perimeter**2 <= .77:
            continue
        if not any(abs(x+width/2-ox) < w/4 and abs(y+height/2-oy) < h/4 for ox, oy, w, h in badges):
            if badges:
                return []
            badges.append((x+width/2, y+height/2, width, height))
    if not badges:
        return []
    cx, cy, w, h = (n/scale for n in badges[0])
    x, y = cx-w/2, cy-h/2
    digits = []
    for margin in (.15, .23):
        center = band.crop((round(x+margin*w), round(y+margin*h), round(x+(1-margin)*w), round(y+(1-margin)*h)))
        read = engine(center, use_det=False, use_cls=False)
        if not read.txts or len(read.txts) != 1 or not re.fullmatch(r"[0-9]", read.txts[0]) or read.scores[0] < .99:
            return []
        digits.append(read.txts[0])
    if digits[0] != digits[1]:
        return []
    edge = round(x+w)
    before = read_words(engine(band.crop((0, 0, round(x), band.height)), use_det=True, use_cls=True), left, top)
    after = read_words(engine(band.crop((edge, 0, band.width, band.height)), use_det=True, use_cls=True), left+edge, top)
    return before + [Word(digits[0], .99, left+x, top+y, left+x+w, top+y+h)] + after


def reread_brand(target, words, photo, engine):
    # On a reduced phone photo a single detection may span several letters and a logo.
    # Use the outer visible letters to locate one sign, then read its pixels independently.
    brand = INDUSTRY.sub("", target)
    if len(brand) < 3:
        return None
    bands = [(a, b) for a in words if a.score >= .75 and a.text.startswith(brand[:2])
             for b in words if b.text.endswith(brand[-1]) and b.score >= .5 and
             (a == b or (b.left > a.left and b.right > a.right and
                         min(a.height, b.height) >= .5 * max(a.height, b.height) and
                         abs((a.top+a.bottom)-(b.top+b.bottom)) < min(a.height, b.height) and
                         b.right-a.left <= (len(brand)+2) * max(a.height, b.height)))]
    if len(bands) != 1:
        return None
    a, b = bands[0]
    top, bottom = min(a.top, b.top), max(a.bottom, b.bottom)
    height = bottom - top
    left = max(0, int(a.left - .18*height))
    upper = max(0, int(top - .30*height))
    right = min(photo.width, int(b.right + .18*height))
    lower = min(photo.height, int(bottom + .30*height))
    def in_band(w):
        return a.left <= (w.left+w.right)/2 <= b.right and top <= (w.top+w.bottom)/2 <= bottom
    band = photo.crop((left, upper, right, lower))
    detail = [w for w in read_words(engine(band, use_det=True, use_cls=True), left, upper) if in_band(w)]
    if (a == b or a.right > b.left) and not any(w.text.isdigit() for w in detail):
        separated = [w for w in read_emblem(band, engine, left, upper) if in_band(w)]
        if separated:
            detail = separated
    if len(detail) < 2:
        return None
    # Keep all neighbouring signs in view and never drop a separately detected numeral.
    combined = [w for w in words if not in_band(w) or
                (w.text.isdigit() and w.score >= .94 and all(v.text != w.text for v in detail))]
    return combined + detail, detail


def decide(name, lines, layout_match=None):
    target = normalized(name)
    branch = BRANCH.search(target)
    core = BRANCH.sub("", target)
    if (not re.search(r"[a-z0-9㐀-鿿]", core) or not INDUSTRY.sub("", core)
            or core in {"门店", "店名", "门店名称", "未知", "未命名", "测试", "无", "欢迎光临", "营业中", "扫码支付", "开业大吉", "24小时营业"}
            or re.fullmatch(r"(?:1[3-9]\d{9}|[0-9-]{8,})", core)
            or not re.fullmatch(r"(?:[^()]|\([^()]+\))+", target) or BRANCH.search(core) or len(core) < 2):
        return "INVALID_NAME", "请填写招牌上的完整店名，不能只填业态、分店名或占位文字"
    if not lines:
        return UNCLEAR
    if branch:
        requested = branch.group(1)
        for text, score, _ in lines:
            label = normalized(text)
            if label.startswith("(") and label.endswith(")"):
                label = label[1:-1]
            if label in {target, core, requested} or score < .88 or SHOP_NOTICE.fullmatch(label):
                continue
            if (re.fullmatch(r"[a-z0-9\u3400-\u9fff]{1,12}店", label) or
                    (label.startswith(core) and BRANCH.search(label))):
                return "MISMATCH", "门头上的分店名称与填写内容不一致，请核对分店名称或重新拍摄。"
        lines = [(t, score, h) for t, score, h in lines if normalized(t).strip("()") != requested]
        if not lines:
            return UNCLEAR
    if layout_match and not (branch and INDUSTRY.search(branch.group(1))):
        proof = layout_match(core)
        if proof is True:
            return "MATCH", "门头店名与提报一致"
        if proof is False:
            return UNCLEAR
    largest = max(height for _, _, height in lines)
    # For single OCR strings keep the original prominence and confidence requirements.
    prominent = [(normalized(t), score) for t, score, height in lines if height >= .70 * largest]
    # Business notices next to a full name are not competing storefront identities.
    prominent = [(t, score) for t, score in prominent
                 if not SHOP_NOTICE.fullmatch(t) and not re.fullmatch(r"[<>←→↑↓➜➤]+", t)]
    names = {t for t, _ in prominent}
    if len(names) != 1:
        return UNCLEAR
    sign = names.pop()
    confidence = min(score for _, score in prominent)
    # A stylized club suffix can be misread on the main fascia. Require both the
    # complete printed name and the same signed short name elsewhere in this photo.
    if not branch and core.endswith("台球俱乐部") and .70 <= confidence < .90:
        short = core[:-3]
        secondary = {normalized(t) for t, score, height in lines if height < .70 * largest and score >= .98}
        if (len(short) >= 4 and sign.startswith(short) and len(sign) == len(core)
                and re.fullmatch(r"[㐀-鿿]{3}", sign[len(short):])
                and any(a == b for a, b in zip(sign[len(short):], "俱乐部"))
                and not sign.endswith(("店", "馆", "厅")) and {short, core} <= secondary):
            return "MATCH", "门头商号、照片中完整店名及简称一致"
    if confidence < .96:
        return UNCLEAR
    if sign == target or (sign == core and not (branch and INDUSTRY.search(branch.group(1)))):
        return "MATCH", "门头店名与提报一致"
    # 同一独立商号常把“台球厅/台球馆”简称为“台球”。只归一业态后缀。
    billiards = r"(?:台球俱乐部|台球厅|台球馆|台球室|台球)$"
    if not branch and not BRANCH.search(sign) and re.search(billiards, sign) and re.search(billiards, core):
        brand = re.sub(billiards, "", core)
        if (len(brand) >= 2 and re.search(r"[a-z㐀-鿿]", brand) and
                not INDUSTRY.search(brand) and brand == re.sub(billiards, "", sign)):
            return "MATCH", "门头商号一致，台球业态名称已核对"
    # A cropped brand, a branch discrepancy or an OCR look-alike cannot prove a mismatch.
    prefix1, prefix2 = INDUSTRY.sub("", BRANCH.sub("", sign)), INDUSTRY.sub("", core)
    if (confidence >= .98 and INDUSTRY.search(BRANCH.sub("", sign)) and INDUSTRY.search(core)
            and min(len(prefix1), len(prefix2)) >= 2 and prefix1 not in prefix2 and prefix2 not in prefix1
            and SequenceMatcher(None, prefix1, prefix2).ratio() < .45):
        return "MISMATCH", "门店名称和门头照不一致，照片中识别到「" + sign[:100] + "」，请修改店名或重新拍摄。"
    return "UNREADABLE", "填写的名称与识别到的招牌文字未能匹配，请按门头填写完整名称或重新拍照"


def main():
    from rapidocr import RapidOCR, OCRVersion, ModelType
    params = {"EngineConfig.onnxruntime.intra_op_num_threads": 1, "EngineConfig.onnxruntime.inter_op_num_threads": 1}
    if os.getenv("RIGOUR_STOREFRONT_OCR_MODEL", os.getenv("RIGOUR_VOUCHER_OCR_MODEL", "PP-OCRv6")) == "PP-OCRv4":
        for stage in ("Det", "Rec"):
            params[stage + ".ocr_version"] = OCRVersion.PPOCRV4
            params[stage + ".model_type"] = ModelType.MOBILE
    from PIL import Image, ImageOps
    image, output = sys.argv[1:]
    engine = RapidOCR(params=params)
    with Image.open(image) as source:
        photo = ImageOps.exif_transpose(source).convert("RGB")
    result = engine(photo)
    lines = []
    words = read_words(result)
    if result.txts:
        for text, score, box in zip(result.txts, result.scores, result.boxes):
            height = min(((box[3] - box[0]) ** 2).sum() ** .5, ((box[2] - box[1]) ** 2).sum() ** .5)
            lines.append((text, score, height))

    def pixel(x, y):
        return photo.getpixel((min(photo.width-1,max(0,round(x))), min(photo.height-1,max(0,round(y)))))

    def confirm(word):
        # The full photo can lose a stylized glyph. Verify it again at its actual position.
        pad = .35 * word.height
        left, top = max(0,int(word.left-pad)), max(0,int(word.top-pad))
        crop = photo.crop((left, top, min(photo.width,int(word.right+pad)), min(photo.height,int(word.bottom+pad))))
        detail = engine(crop, use_det=True, use_cls=True)
        if not detail.txts:
            return False
        for text, score, box in zip(detail.txts, detail.scores, detail.boxes):
            cx, cy = box.mean(axis=0)
            if (normalized(text) == word.text and score >= .96 and
                    word.left <= cx+left <= word.right and word.top <= cy+top <= word.bottom):
                return True
        return False

    def layout(target):
        if matches_layout(target, words, pixel, confirm):
            return True
        refined = reread_brand(target, words, photo, engine)
        if refined:
            combined, detail = refined
            if matches_layout(target, combined, pixel, confirm):
                return True
            # A sharp numeral on the same sign contradicts a whole-line reading that omitted it.
            if any(w.score >= .96 and w.text.isdigit() and w.text not in target for w in detail):
                return False
        return None

    decision, reason = decide(sys.stdin.read(), lines, layout)
    if decision == "UNREADABLE":
        # Quality feedback never substitutes for the submitted name or location.
        low, high = photo.convert("L").resize((128, 128)).getextrema()
        if high - low < 45:
            reason = "门头照片明暗对比过低，请避开逆光或反光，点按招牌对焦后在原单补拍。"
        elif words and max(word.height for word in words) < photo.height * .025:
            reason = "照片中招牌文字过小，请靠近正面拍摄，保留完整店名和分店名，在原单补拍。"
    with open(output, "w", encoding="utf-8") as target:
        json.dump({"decision": decision, "reason": reason}, target, ensure_ascii=False)


if __name__ == "__main__":
    main()
