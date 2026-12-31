package com.rigour.merchant.infrastructure.persistence.repository;

/** Shared display state; effective-visit accounting always uses the persisted business status. */
final class StoreVisitDisplaySql {
    private StoreVisitDisplaySql() {}
    // A manual verdict can retain an interruption reason. Only the current status and source
    // determine whether an interrupted personal visit is still awaiting review.
    static final String PENDING_INTERRUPTION =
            "v.status_code='SUBMITTED' AND v.review_source IN ('PERMISSION_LOST','WORK_DAY_CUTOFF')";
    // Both the fieldwork form and the older inline outcome are CRM facts.
    private static final String CONTACT_RESULT = """
        CASE WHEN COALESCE((SELECT JSON_UNQUOTE(JSON_EXTRACT(f.accepted_json,'$.draft.contactOutcome'))
          FROM crm_visit_fieldwork f WHERE f.tenant_id=v.tenant_id AND f.visit_id=v.id),v.reported_contact_outcome)='CONTACTED'
          THEN 'COMMUNICATED' ELSE 'VISITED' END
        """;
    // The customer-facing result must not flip to a technical state during processing or appeal.
    static final String RESULT = """
        CASE WHEN v.review_source='CANCELLED' THEN 'CANCELLED'
        WHEN v.status_code='EFFECTIVE' THEN 'EFFECTIVE'
        WHEN v.review_source='RISK' OR v.status_code='VOID' THEN 'VOID'
        WHEN v.review_source IN ('PERMISSION_LOST','WORK_DAY_CUTOFF')
          OR (v.review_source='MANUAL' AND v.status_code='INVALID' AND v.submitted_at IS NULL) THEN 'INTERRUPTED'
        WHEN v.checked_out_at IS NOT NULL AND v.submitted_at IS NOT NULL
          AND v.status_code IN ('SUBMITTED','INVALID') THEN %s
        WHEN v.status_code='IN_PROGRESS' AND v.checked_out_at IS NOT NULL THEN 'PENDING_SUBMIT'
        WHEN v.status_code='IN_PROGRESS' THEN 'IN_PROGRESS'
        ELSE 'UNKNOWN' END
        """.formatted(CONTACT_RESULT);
    static final String STATE="""
        CASE WHEN v.review_source='CANCELLED' THEN 'CANCELLED'
        WHEN v.status_code='EFFECTIVE' THEN 'EFFECTIVE'
        WHEN v.review_reason='OFFLINE_LOCATION_REVIEW' AND EXISTS(SELECT 1 FROM crm_visit_appeal a
          WHERE a.tenant_id=v.tenant_id AND a.visit_id=v.id AND a.status='PENDING'
          AND a.original_reason='OFFLINE_LOCATION_REVIEW') THEN 'PROCESSING'
        WHEN EXISTS(SELECT 1 FROM crm_visit_appeal a WHERE a.tenant_id=v.tenant_id AND a.visit_id=v.id
          AND a.status='PENDING' AND NOT (a.original_reason <=> 'RECORDING_SILENCE')) THEN 'APPEALED'
        WHEN v.status_code='SUBMITTED' AND v.review_source='AUTOMATIC'
          AND v.verification_state IN ('PROCESSING','INSUFFICIENT','ERROR') THEN v.verification_state
        WHEN v.checked_out_at IS NOT NULL AND v.submitted_at IS NOT NULL
          AND v.status_code IN ('SUBMITTED','INVALID') AND COALESCE(v.review_source,'') NOT IN ('RISK','WORK_DAY_CUTOFF','PERMISSION_LOST')
        THEN %s
        WHEN v.checked_out_at IS NOT NULL AND v.submitted_at IS NULL AND v.status_code='IN_PROGRESS' THEN 'PENDING_SUBMIT'
        WHEN v.verification_state='INSUFFICIENT' THEN 'INSUFFICIENT'
        WHEN v.status_code='SUBMITTED' THEN v.verification_state ELSE v.status_code END
        """.formatted(CONTACT_RESULT);
}
