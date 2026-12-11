-- Older Sales check-ins kept only the policy version. Restore its explicit off switch.
UPDATE sales_visit v
JOIN sales_visit_policy_version p ON p.tenant_id = v.tenant_id AND p.id = v.visit_policy_version_id
SET v.recording_no_speech_limit = 0
WHERE v.crm_visit_id IS NULL AND v.recording_no_speech_limit IS NULL
  AND JSON_EXTRACT(p.capture_rules_json, '$.maximumNoSpeechPercent') = CAST('0' AS JSON);
