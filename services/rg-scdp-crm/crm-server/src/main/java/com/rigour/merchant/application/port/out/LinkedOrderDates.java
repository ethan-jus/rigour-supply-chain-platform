package com.rigour.merchant.application.port.out;

import java.time.Instant;
import java.util.List;

public interface LinkedOrderDates {
    record Range(Instant first, Instant last) {
        public Range {
            if ((first == null) != (last == null) || first != null && first.isAfter(last))
                throw new IllegalArgumentException("归店交易日期无效");
        }
        public Range include(Range r) {
            if (r.first == null) return this;
            if (first == null) return r;
            return new Range(first.isBefore(r.first) ? first : r.first, last.isAfter(r.last) ? last : r.last);
        }
    }
    record Link(String id, String storeId, boolean active, Range current) {}
    record Change(String storeId, List<Link> before, Range dates) {}
    List<String> tenants();
    List<Link> links(String tenant);
    void apply(String tenant, List<Change> changes, Instant now);
}
