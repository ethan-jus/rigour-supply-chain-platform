INSERT INTO data_dictionary (tenant_key,dictionary_code,dictionary_name,dictionary_type,allow_new_items,created_by)
SELECT 'GLOBAL','PAYMENT_RISK_LEVEL','回款风险等级','ORDER',TRUE,'SYSTEM'
WHERE NOT EXISTS (SELECT 1 FROM data_dictionary WHERE tenant_key='GLOBAL' AND dictionary_code='PAYMENT_RISK_LEVEL');

INSERT INTO data_dictionary_item (tenant_key,dictionary_code,dictionary_item_code,dictionary_item_name,ordinal,created_by)
SELECT 'GLOBAL','PAYMENT_RISK_LEVEL',seed.code,seed.name,seed.ordinal,'SYSTEM' FROM (
    SELECT 'LOW' code,'低风险' name,10 ordinal UNION ALL SELECT 'MEDIUM','中风险',20
    UNION ALL SELECT 'HIGH','高风险',30 UNION ALL SELECT 'SEVERE','严重风险',40 UNION ALL SELECT 'UNKNOWN','待确认',50
) seed WHERE NOT EXISTS (
    SELECT 1 FROM data_dictionary_item i WHERE i.tenant_key='GLOBAL' AND i.dictionary_code='PAYMENT_RISK_LEVEL'
        AND (i.dictionary_item_code=seed.code OR (i.dictionary_item_name=seed.name AND i.canonical_item_code IS NULL))
);
