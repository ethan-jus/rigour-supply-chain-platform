package com.rigour.merchant.application.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 只用于查找候选。提报、地址和身份核验仍使用完整原文。 */
public record StoreSearchTerm(String text, List<String> brands, boolean billiards, String numberPattern) {
    public static final String VENUE = "台球|桌球|球房|球厅|斯诺克|撞球";
    private static final Pattern VENUE_NAME = Pattern.compile(VENUE);
    private static final Pattern SUFFIX = Pattern.compile("(?:(?:台球|桌球)(?:馆|厅|房)?|棋牌|俱乐部|球房|球厅|会所|娱乐中心|斯诺克|撞球)+$");
    private static final String STANDARD = "零一二三四五六七八九十";
    private static final String FORMAL = "零壹贰叁肆伍陆柒捌玖拾";

    public static StoreSearchTerm of(String keyword) {
        String text = LeadMapCheck.normalized(keyword);
        String core = SUFFIX.matcher(text.replace("·","").replace("•","")).replaceFirst("");
        boolean venue = VENUE_NAME.matcher(text).find();
        if (core.length() < 2) return new StoreSearchTerm(text,List.of(),venue,null);
        var brands = new LinkedHashSet<String>();
        brands.add(core);
        brands.add(alternateNumerals(core));
        String pattern = null;
        // 数字品牌只在明确的球馆查询内展开。数字边界避免把其他品牌或门牌号误作候选。
        if (venue && core.matches("[0-9]{2,4}")) {
            brands.add(digitForm(core, "０１２３４５６７８９"));
            for (String alphabet : List.of(STANDARD,FORMAL)) {
                brands.add(digitForm(core,alphabet));
                if (core.length()==2 && core.charAt(0)!='0') {
                    int tens=core.charAt(0)-'0', units=core.charAt(1)-'0';
                    brands.add((tens==1 ? "" : alphabet.substring(tens,tens+1)) + alphabet.charAt(10)
                            + (units==0 ? "" : alphabet.substring(units,units+1)));
                }
            }
            String other = "[^0-9０-９〇" + STANDARD + FORMAL + "百佰千万仟]";
            pattern = "(^|" + other + ")(" + String.join("|",brands) + ")(" + other + "|$)";
        } else if (core.equals(keyword)) {
            brands.remove(core);
        }
        return new StoreSearchTerm(text,List.copyOf(brands),venue,pattern);
    }

    boolean matches(String name,String address) {
        String title = LeadMapCheck.normalized(name);
        boolean literalName=title.contains(text), literalAddress=LeadMapCheck.normalized(address).contains(text);
        if (numberPattern!=null) {
            Pattern boundary = Pattern.compile(numberPattern);
            return (literalAddress && boundary.matcher(LeadMapCheck.normalized(address)).find())
                    || (VENUE_NAME.matcher(title).find() && boundary.matcher(title).find());
        }
        return literalName || literalAddress || ((!billiards || VENUE_NAME.matcher(title).find())
                && brands.stream().anyMatch(title::contains));
    }

    private static String digitForm(String core,String digits) {
        var out = new StringBuilder();
        for (char ch:core.toCharArray()) out.append(digits.charAt(ch-'0'));
        return out.toString();
    }

    private static String alternateNumerals(String core) {
        var out=new StringBuilder();
        for (char ch:core.toCharArray()) {
            int regular=STANDARD.indexOf(ch), formal=FORMAL.indexOf(ch);
            out.append(regular>=0 ? FORMAL.charAt(regular) : formal>=0 ? STANDARD.charAt(formal) : ch);
        }
        return out.toString();
    }
}
