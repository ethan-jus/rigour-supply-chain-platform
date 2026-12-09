"""Check the submitted name against readable, prominent storefront signage before admission."""
import json
import os
import re
import sys
import unicodedata
from difflib import SequenceMatcher

BRANCH = re.compile(r"\(([^()]{1,20}(?:店|馆))\)$")
INDUSTRY = re.compile(r"(?:台球俱乐部|台球会所|台球厅|台球馆|台球室|台球|俱乐部|运动馆|体育用品店|体育用品|便利店|球房|球馆)$")
# Common service messages are not separate branch labels.
SHOP_NOTICE = re.compile(r"(?:欢迎(?:光临|来到)(?:本店)?|(?:欢迎|请)?(?:到店|进店)(?:消费|咨询|体验)?|本店)$")
UNCLEAR = ("UNREADABLE", "照片无法辨别门店名称，请正面重新拍摄，确保完整招牌入镜、文字清晰。")


def normalized(text):
    return "".join(unicodedata.normalize("NFKC", text).casefold().split())


def decide(name, lines):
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
    largest = max(height for _, _, height in lines)
    # Competing prominent signs, faint letters and fragmented names cannot pass the photo gate.
    prominent = [(normalized(t), score) for t, score, height in lines if height >= .70 * largest]
    names = {t for t, _ in prominent}
    if len(names) != 1:
        return UNCLEAR
    sign = names.pop()
    confidence = min(score for _, score in prominent)
    if confidence < .96:
        return UNCLEAR
    if sign == target or (sign == core and not (branch and INDUSTRY.search(branch.group(1)))):
        return "MATCH", "门头店名与提报一致"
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
    image, output = sys.argv[1:]
    result = RapidOCR(params=params)(image)
    lines = []
    if result.txts:
        for text, score, box in zip(result.txts, result.scores, result.boxes):
            height = min(((box[3] - box[0]) ** 2).sum() ** .5, ((box[2] - box[1]) ** 2).sum() ** .5)
            lines.append((text, score, height))
    decision, reason = decide(sys.stdin.read(), lines)
    with open(output, "w", encoding="utf-8") as target:
        json.dump({"decision": decision, "reason": reason}, target, ensure_ascii=False)


if __name__ == "__main__":
    main()
