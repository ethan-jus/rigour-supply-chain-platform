package com.rigour.merchant.infrastructure.persistence.repository;

/** A completed visit is an on-site submission, independently of its evidence verdict. */
final class StoreVisitCompletionSql {
    private StoreVisitCompletionSql() {}

    private static final String COMPLETED = """
            %1$s.work_mode='OWNER'
            AND %1$s.checked_out_at IS NOT NULL AND %1$s.submitted_at IS NOT NULL
            AND %1$s.status_code IN ('SUBMITTED','EFFECTIVE','INVALID')
            AND COALESCE(%1$s.review_source,'') NOT IN ('CANCELLED','RISK','WORK_DAY_CUTOFF','PERMISSION_LOST')
            """;
    static final String CURRENT = COMPLETED.formatted("v");
    // Deduplicate across periods and ownership cycles, within the same salesperson and tenant.
    static final String FIRST = CURRENT + """
            AND NOT EXISTS (
                SELECT 1 FROM crm_visit p
                WHERE p.tenant_id=v.tenant_id AND p.salesperson_id=v.salesperson_id AND p.store_id=v.store_id
                  AND (p.visited_at<v.visited_at OR (p.visited_at=v.visited_at AND p.id<v.id))
                  AND %s
            )
            """.formatted(COMPLETED.formatted("p"));
}
