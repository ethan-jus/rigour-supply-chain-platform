package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.model.OrderRegisterModels.Settlement;
import com.rigour.tenant.iam.client.SupplyAuthorizationContext;

/** 每个台账页面只合并授予该页面的角色范围。 */
public enum RegisterPage {
    ORDERS("order:register-orders:read"),
    LINES("order:register-lines:read"),
    PAYMENTS("order:register-payments:read");

    // Job-scoped counters: never populate the interactive page cache during a bulk read.
    private static final ScopedValue<Snapshot> SNAPSHOT = ScopedValue.newInstance();

    public record ExportKey(long id, long orderId) {}

    public static final class Snapshot {
        final RegisterDepartments.Tree departments = new RegisterDepartments.Tree();
        private java.util.List<ExportKey> keys;
        private final java.util.Map<String, java.util.Map<Long, Settlement>> settlements = new java.util.HashMap<>();

        public java.util.Map<Long, Settlement> settlements(
                String tenant, java.util.function.Supplier<java.util.Map<Long, Settlement>> read) {
            return settlements.computeIfAbsent(tenant, ignored -> read.get());
        }

        public java.util.List<ExportKey> keys(
                java.util.function.Supplier<java.util.List<ExportKey>> fetch) {
            if (keys == null) {
                var result = fetch.get();
                if (result.size() > com.rigour.shared.export.ExportJobs.MAX_ROWS)
                    throw new com.rigour.shared.core.exception.RequestValidationException(
                            "每次最多导出 5 万行，请缩小范围");
                keys = java.util.List.copyOf(result);
            }
            return keys;
        }

        private final java.util.Map<String, Long> counts = new java.util.HashMap<>();
        public int businessOffset;
        public int sourceOffset;

        public long count(String key, java.util.function.LongSupplier read) {
            return counts.computeIfAbsent(key, k -> read.getAsLong());
        }
    }

    public static Snapshot snapshot() {
        return SNAPSHOT.isBound() ? SNAPSHOT.get() : null;
    }

    static void readSnapshot(Runnable task) {
        ScopedValue.where(SNAPSHOT, new Snapshot()).run(task);
    }

    private final String action;

    // 导出必须同时满足页面和导出动作的范围，绑定只在当前分页读取期间有效。
    private static final ScopedValue<String> EXPORT = ScopedValue.newInstance();

    public static <T> T duringExport(String permission, java.util.function.Supplier<T> read) {
        if (SupplyAuthorizationContext.current().isEmpty()) return read.get();
        SupplyAuthorizationContext.requireAction(permission);
        return ScopedValue.where(EXPORT, permission).call(read::get);
    }

    public static String exportPermission() {
        return EXPORT.isBound() ? EXPORT.get() : null;
    }

    public static String cacheKey(String operation) {
        return EXPORT.isBound() ? operation + "-" + EXPORT.get() : operation;
    }

    RegisterPage(String action) {
        this.action = action;
    }

    public String permission() {
        return SupplyAuthorizationContext.current().isPresent() ? action : "order:read";
    }
}
