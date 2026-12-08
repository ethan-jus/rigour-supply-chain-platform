UPDATE sales_recording_analysis a
JOIN sales_visit v ON v.tenant_id = a.tenant_id AND v.id = a.visit_id
SET a.status = 'CANCELLED', a.lease_id = NULL, a.lease_until = NULL, a.updated_at = UTC_TIMESTAMP(6)
WHERE v.status = 'CANCELLED' AND a.status IN ('PENDING', 'PROCESSING', 'FAILED');
