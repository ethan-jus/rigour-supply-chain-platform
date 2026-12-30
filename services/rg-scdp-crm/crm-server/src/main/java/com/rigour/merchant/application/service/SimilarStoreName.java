package com.rigour.merchant.application.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 只用于提报前的候选提示，绝不作为门店身份、自动合并或直接准入的依据。 */
record SimilarStoreName(String original, String keyword, List<String> aliases, boolean distinctive) {
    private static final Pattern BRANCH = Pattern.compile("\\([^()]{1,40}\\)$");
    private static final Pattern END = Pattern.compile(
            "(?:台球馆|台球厅|台球房|桌球馆|桌球厅|桌球房|台球|桌球|球厅|球房|俱乐部|会馆|会所|"
            + "斯诺克|撞球|棋牌|娱乐中心|运动中心|自助|无人|24小时|24h)$");

    private static String title(String value) {
        return LeadMapCheck.normalized(value).replace("·","").replace("•","");
    }

    private static String core(String title) {
        String value=BRANCH.matcher(title).replaceFirst("");
        // 依次去掉词尾，保留商号本身。绝不在店名中间做包含匹配。
        for (var suffix=END.matcher(value); suffix.find(); suffix=END.matcher(value))
            value=value.substring(0,suffix.start());
        return value;
    }

    static SimilarStoreName of(String name) {
        String original=title(name);
        String keyword=core(original);
        if (keyword.codePoints().filter(Character::isLetterOrDigit).count()<2)
            return new SimilarStoreName(original,original,List.of(original),false);
        var aliases=new LinkedHashSet<String>();
        aliases.add(keyword);
        aliases.addAll(StoreSearchTerm.of(keyword+"台球").brands());
        return new SimilarStoreName(original,keyword,List.copyOf(aliases),true);
    }

    List<String> sqlTerms() {
        return aliases.stream().flatMap(a -> StoreSearchTerm.sqlVariants(a).stream()).distinct().toList();
    }

    int rank(String name) {
        String actual=title(name);
        if (original.equals(actual)) return 0;
        if (!distinctive || !aliases.contains(core(actual))) return Integer.MAX_VALUE;
        return BRANCH.matcher(actual).find() ? 3 : aliases.contains(actual) ? 2 : 1;
    }
}
