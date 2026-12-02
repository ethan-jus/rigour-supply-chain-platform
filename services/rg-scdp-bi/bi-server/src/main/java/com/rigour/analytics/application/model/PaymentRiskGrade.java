package com.rigour.analytics.application.model;

/** 商品账龄在当前查询日及历史认定日采用同一判定规则。 */
public final class PaymentRiskGrade {
    private PaymentRiskGrade() {}

    public static String classify(long days, boolean cloth, boolean known) {
        if (!known || days < 0) return "UNKNOWN";
        int interval = cloth ? 10 : 30;
        return days <= interval ? "LOW" : days <= interval * 2L ? "MEDIUM"
                : days <= interval * 3L ? "HIGH" : "SEVERE";
    }
}
