package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只用于查找候选。提报、地址和身份核验仍使用完整原文。 */
public record StoreSearchTerm(String text, List<String> brands, boolean billiards, String numberPattern, String branch) {
    public static final String VENUE = "台球|桌球|球房|球厅|斯诺克|撞球";
    private static final Pattern VENUE_NAME = Pattern.compile(VENUE);
    private static final List<String> DINING_TERMS = List.of("饭店", "饭馆", "餐厅", "餐馆");
    // 只取餐馆、快餐。天地图的 110101 等与高德分类含义不同，不能混用。
    private static final List<String> TIANDITU_DINING = List.of("110101", "110102", "110200");
    private static final Pattern AMAP_DINING = Pattern.compile("050[1-3][0-9]{2}");
    private static final Pattern SUFFIX = Pattern.compile("(?:(?:台球|桌球)(?:馆|厅|房)?|棋牌|俱乐部|球房|球厅|会所|娱乐中心|斯诺克|撞球)+$");
    private static final Pattern TRAILING_BRANCH = Pattern.compile("^(.+?)\\(([^()]{1,40})\\)$");
    private static final String STANDARD = "零一二三四五六七八九十";
    private static final String FORMAL = "零壹贰叁肆伍陆柒捌玖拾";

    public static StoreSearchTerm of(String keyword) {
        String text = LeadMapCheck.normalized(keyword);
        String headText = text;
        String branch = null;
        Matcher branchMatcher = TRAILING_BRANCH.matcher(text);
        if (branchMatcher.matches()) {
            String head = branchMatcher.group(1);
            String tag = stripPunctuation(branchMatcher.group(2));
            if (head.length() >= 2 && !tag.isEmpty()) {
                headText = head;
                branch = tag;
            }
        }
        String cleanHead = stripPunctuation(headText);
        String core = SUFFIX.matcher(cleanHead).replaceFirst("");
        boolean venue = VENUE_NAME.matcher(headText).find();
        if (core.length() < 2) return new StoreSearchTerm(text, List.of(), venue, null, branch);
        String numericCore = core.matches("[0-9]{2,4}") ? core : parseChineseDigits(core);
        var brands = new LinkedHashSet<String>();
        brands.add(core);
        brands.add(alternateNumerals(core));
        String pattern = null;
        // 数字品牌只在明确的球馆查询内展开。区分阿拉伯数字与中文数字边界，避免误排“49万达/49 24h/4924h/49一号/147百汇”同时拦截“149/一百四十九”。
        if (venue && numericCore != null && numericCore.matches("[0-9]{2,4}")) {
            var arabic = new LinkedHashSet<String>();
            arabic.add(numericCore);
            arabic.add(digitForm(numericCore, "０１２３４５６７８９"));
            var chinese = expandChineseNumerals(numericCore);
            brands.addAll(arabic);
            brands.addAll(chinese);
            String nonArabic = "[^0-9０-９]";
            String afterArabic = "([^0-9０-９]|24[hH小时]|$)";
            String nonChinese = "[^0-9０-９〇" + STANDARD + FORMAL + "百佰千万仟两]";
            pattern = "((^|" + nonArabic + ")(" + String.join("|", arabic) + ")" + afterArabic
                    + "|(^|" + nonChinese + ")(" + String.join("|", chinese) + ")(" + nonChinese + "|$))";
        } else if (branch == null && core.equals(text)) {
            brands.remove(core);
        }
        return new StoreSearchTerm(text, List.copyOf(brands), venue, pattern, branch);
    }

    /** 周边搜餐饮类别时优先使用地图分类。具体店名仍按原词匹配，不因同为餐馆而扩大搜索。 */
    boolean matchesNearby(Poi poi) {
        if (!DINING_TERMS.contains(text)) return matches(poi.name(), poi.address());
        if ("TIANDITU".equals(poi.provider()) && poi.tiandituTypeCode() != null) {
            return TIANDITU_DINING.contains(poi.tiandituTypeCode());
        }
        if ("AMAP".equals(poi.provider()) && poi.typeCode() != null) {
            boolean classified = false;
            for (String raw : poi.typeCode().split("[;|]")) {
                String code = raw.strip();
                if (AMAP_DINING.matcher(code).matches()) return true;
                if (code.matches("[0-9]{6}") && !code.equals("050000")) classified = true;
            }
            if (classified) return false;
        }
        // 老版集成服务或未细分的候选只按标题兜底，地址中写着“饭店旁”不能入选。
        String title = stripPunctuation(LeadMapCheck.normalized(poi.name()));
        return DINING_TERMS.stream().anyMatch(title::contains);
    }

    boolean matches(String name, String address) {
        String title = LeadMapCheck.normalized(name);
        String cleanTitle = stripPunctuation(title);
        String spacedTitle = spacedNormalized(name);
        String normalizedAddress = LeadMapCheck.normalized(address);
        String cleanText = stripPunctuation(text);
        boolean literalName = title.contains(text) || (!cleanText.isEmpty() && cleanTitle.contains(cleanText));
        boolean literalAddress = normalizedAddress.contains(text);
        boolean branchOk = branch == null || title.contains(branch) || cleanTitle.contains(branch);
        if (numberPattern != null) {
            Pattern boundary = Pattern.compile(numberPattern);
            boolean addressHit = literalAddress && boundary.matcher(normalizedAddress).find();
            boolean nameHit = VENUE_NAME.matcher(title).find() && branchOk
                    && (boundary.matcher(spacedTitle).find() || boundary.matcher(cleanTitle).find());
            return addressHit || nameHit;
        }
        if (literalName || literalAddress) return true;
        return branchOk && (!billiards || VENUE_NAME.matcher(title).find())
                && brands.stream().anyMatch(b -> title.contains(b) || cleanTitle.contains(b));
    }

    /** 为 MySQL 名录匹配生成半角/全角等价变体，避免全角字母数字（如 ＡＢＣ）漏查。 */
    public static List<String> sqlVariants(String value) {
        if (value == null || value.isEmpty()) return List.of();
        var variants = new LinkedHashSet<String>();
        variants.add(value);
        String upperFw = toFullWidthAscii(value.toUpperCase(Locale.ROOT));
        String lowerFw = toFullWidthAscii(value.toLowerCase(Locale.ROOT));
        if (!upperFw.equals(value)) variants.add(upperFw);
        if (!lowerFw.equals(value)) variants.add(lowerFw);
        return List.copyOf(variants);
    }

    private static String toFullWidthAscii(String value) {
        var out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if ((ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) {
                out.append((char) (ch + 0xFEE0));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static String spacedNormalized(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replace("·", "")
                .replace("•", "");
    }

    private static String stripPunctuation(String value) {
        return value.replace("·", "").replace("•", "");
    }

    private static String parseChineseDigits(String core) {
        if (core.length() < 2 || core.length() > 8) return null;
        boolean hasUnit = false;
        for (int i = 0; i < core.length(); i++) {
            char ch = core.charAt(i);
            if (ch == '十' || ch == '拾' || ch == '百' || ch == '佰' || ch == '千' || ch == '仟') {
                hasUnit = true;
                break;
            }
        }
        if (!hasUnit) {
            if (core.length() > 4) return null;
            var out = new StringBuilder();
            for (char ch : core.toCharArray()) {
                int d = chineseDigit(ch, false);
                if (d < 0) return null;
                out.append(d);
            }
            return out.length() >= 2 && out.length() <= 4 ? out.toString() : null;
        }
        int total = 0;
        int current = -1;
        int lastUnit = 10000;
        for (int i = 0; i < core.length(); i++) {
            char ch = core.charAt(i);
            int unit = chineseUnit(ch);
            if (unit > 0) {
                if (unit >= lastUnit) return null;
                int factor = current >= 0 ? current : (unit == 10 ? 1 : -1);
                if (factor < 1 || factor > 9) return null;
                total += factor * unit;
                current = -1;
                lastUnit = unit;
            } else {
                int d = chineseDigit(ch, true);
                if (d < 0 || current >= 0) return null;
                if (d == 0) {
                    if (total == 0) return null;
                    continue;
                }
                current = d;
            }
        }
        if (current >= 0) total += current;
        return total >= 10 && total <= 9999 ? Integer.toString(total) : null;
    }

    private static int chineseUnit(char ch) {
        return switch (ch) {
            case '十', '拾' -> 10;
            case '百', '佰' -> 100;
            case '千', '仟' -> 1000;
            default -> 0;
        };
    }

    private static int chineseDigit(char ch, boolean allowLiang) {
        if (ch == '〇') return 0;
        if (allowLiang && ch == '两') return 2;
        int std = STANDARD.indexOf(ch);
        if (std >= 0 && std <= 9) return std;
        int frm = FORMAL.indexOf(ch);
        if (frm >= 0 && frm <= 9) return frm;
        return -1;
    }

    private static LinkedHashSet<String> expandChineseNumerals(String numericCore) {
        var chinese = new LinkedHashSet<String>();
        for (int form = 0; form < 2; form++) {
            String digits = form == 0 ? STANDARD : FORMAL;
            String ten = form == 0 ? "十" : "拾";
            String hundred = form == 0 ? "百" : "佰";
            String thousand = form == 0 ? "千" : "仟";
            chinese.add(digitForm(numericCore, digits));
            int value = Integer.parseInt(numericCore);
            if (numericCore.length() == 2 && value >= 10) {
                int t = value / 10, u = value % 10;
                chinese.add((t == 1 ? "" : digits.substring(t, t + 1)) + ten + (u == 0 ? "" : digits.substring(u, u + 1)));
            } else if (numericCore.length() == 3 && value >= 100) {
                int h = value / 100, t = (value / 10) % 10, u = value % 10;
                String prefix = digits.substring(h, h + 1) + hundred;
                if (t == 0 && u == 0) {
                    chinese.add(prefix);
                } else if (t == 0) {
                    chinese.add(prefix + digits.charAt(0) + digits.charAt(u));
                } else {
                    String tail = (u == 0 ? "" : digits.substring(u, u + 1));
                    chinese.add(prefix + digits.charAt(t) + ten + tail);
                    if (t == 1) chinese.add(prefix + ten + tail);
                }
            } else if (numericCore.length() == 4 && value >= 1000) {
                int k = value / 1000, h = (value / 100) % 10, t = (value / 10) % 10, u = value % 10;
                var sb = new StringBuilder();
                sb.append(digits.charAt(k)).append(thousand);
                boolean zeroPending = false;
                if (h > 0) sb.append(digits.charAt(h)).append(hundred);
                else zeroPending = true;
                if (t > 0) {
                    if (zeroPending) { sb.append(digits.charAt(0)); zeroPending = false; }
                    sb.append(digits.charAt(t)).append(ten);
                } else if (h > 0) zeroPending = true;
                if (u > 0) {
                    if (zeroPending) sb.append(digits.charAt(0));
                    sb.append(digits.charAt(u));
                }
                chinese.add(sb.toString());
            }
        }
        return chinese;
    }

    private static String digitForm(String core, String digits) {
        var out = new StringBuilder();
        for (char ch : core.toCharArray()) out.append(digits.charAt(ch - '0'));
        return out.toString();
    }

    private static String alternateNumerals(String core) {
        var out = new StringBuilder();
        for (char ch : core.toCharArray()) {
            int regular = STANDARD.indexOf(ch), formal = FORMAL.indexOf(ch);
            out.append(regular >= 0 ? FORMAL.charAt(regular) : formal >= 0 ? STANDARD.charAt(formal) : ch);
        }
        return out.toString();
    }
}
