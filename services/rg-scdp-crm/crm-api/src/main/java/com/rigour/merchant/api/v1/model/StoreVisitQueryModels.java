package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

public final class StoreVisitQueryModels {
    private StoreVisitQueryModels() {}
    public record Row(String id,String storeId,String captureId,String name,String address,
            String status,Instant visitedAt,Instant checkedOutAt,String reviewReason,String visitResult) {}
    public record Summary(long totalVisitCount,long effectiveVisitCount,long firstVisitCount) {}
    /** 首页只读取与拜访记录页相同的统计，不返回门店快照或进行中记录。 */
    public record Overview(Summary summary) {}
    public record Page(List<Row> items,long total,Summary summary,Row active) {}
}
