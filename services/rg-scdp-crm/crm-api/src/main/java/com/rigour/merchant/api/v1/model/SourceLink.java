package com.rigour.merchant.api.v1.model;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The B-1 pilot has one sales region. Store and source identities are never interchangeable. */
public final class SourceLink {
    private SourceLink() {}
    public static final String CITY = "610100";
    public static final String SOURCE_READ = "crm:store:source-read";
    public static final String LIBRARY = "crm:store:library-read";
    public static final String MANAGE = "crm:store:manage";
    public static final String CORRECT = "crm:match:correct";
    public static final String LEDGER = "order:register-orders:read";
    public static final String DIRECTORY = "/internal/v1/crm/store-links/xian";
    public static final String HISTORY = "/internal/v1/orders/store-links/history";
    public static final String LINKED_DATES = "/internal/v1/orders/store-links/order-dates";
    public static final String DATES_READ = "order:store-links:dates-read";
    public static final String CRM_SERVICE = "rigour-merchant-crm-service";
    public static final String BASIS = "/internal/v1/analytics/store-links/basis";
    public static final String BASIS_READ = "bi:store-links:read";
    public static final String ORDER_SERVICE = "rigour-order-center-service";

    public record Decision(UUID sourceId, String version, String storeId, UUID linkId,
                           long revision, String reason) {}
    public record Target(String customerId, String storeId, String name, String address) {}
    /** 一条有效归店关系只返回首末有效单时间。无有效单时两者都为空。 */
    public record OrderDates(String linkId, String storeId, java.time.Instant firstAt, java.time.Instant lastAt) {}
    public record OrderSnapshot(String tenantId, List<OrderDates> links) {}
    public record Entry(String sourceName, String sourceCode, String customerCode, List<String> historicalCodes,
                        String branch, String status, long fromMs, long untilMs, Long syncedAt, String sourceObjectId) {}
    public record Preview(String customerId, String customerCode, String sourceCode, String branch,
                          UUID linkId, long revision, String linkedStoreId, boolean writable,
                          String customerName, long fromMs, long untilMs, List<String> approvableStores) {}
    public record Interval(String storeId, long fromMs, long untilMs, String branch) {}
    public record Account(String code, int sourceCount, List<Interval> links) {}
    public record Directory(String region, boolean unrestricted, Map<String,Account> accounts) {}
    public record History(String customerId, String code, long transactionMs) {}
    public record FactIds(List<Long> orders, List<Long> payments) {}
    public record Fact(long id, String basis, BigDecimal amount, String employee) {}
    public record Basis(List<Fact> orders, List<Fact> payments) {}
}
