package com.rigour.order.application.service.sales;

import com.rigour.tenant.iam.client.SupplyAuthorizationContext;

/** 每个台账页面只合并授予该页面的角色范围。 */
public enum RegisterPage {
    ORDERS("order:register-orders:read"),
    LINES("order:register-lines:read"),
    PAYMENTS("order:register-payments:read");

    private final String action;

    // 导出必须同时满足页面和导出动作的范围，绑定只在当前分页读取期间有效。
    private static final ScopedValue<String> EXPORT = ScopedValue.newInstance();

    public static <T> T duringExport(String permission, java.util.function.Supplier<T> read) {
        if (SupplyAuthorizationContext.current().isEmpty()) return read.get();
        SupplyAuthorizationContext.requireAction(permission);
        return ScopedValue.where(EXPORT, permission).call(read::get);
    }

    public static String exportPermission() { return EXPORT.isBound() ? EXPORT.get() : null; }

    public static String cacheKey(String operation) {
        return EXPORT.isBound() ? operation + "-" + EXPORT.get() : operation;
    }

    RegisterPage(String action) { this.action = action; }

    public String permission() {
        return SupplyAuthorizationContext.current().isPresent() ? action : "order:read";
    }
}
