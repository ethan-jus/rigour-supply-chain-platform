-- 台账只依据固定业务编码筛选；租户可维护名称及顺序。
INSERT INTO data_dictionary (tenant_key,dictionary_code,dictionary_name,dictionary_type,allow_new_items,created_by)
SELECT 'GLOBAL','ORDER_SETTLEMENT_METHOD','结清方式','ORDER',FALSE,'SYSTEM'
WHERE NOT EXISTS (SELECT 1 FROM data_dictionary WHERE tenant_key='GLOBAL' AND dictionary_code='ORDER_SETTLEMENT_METHOD');

INSERT INTO data_dictionary_item (tenant_key,dictionary_code,dictionary_item_code,dictionary_item_name,ordinal,created_by)
SELECT 'GLOBAL','ORDER_SETTLEMENT_METHOD',seed.code,seed.name,seed.ordinal,'SYSTEM' FROM (
    SELECT 'RECEIPT' code,'回款结清' name,10 ordinal
    UNION ALL SELECT 'REFUND','退款结清',20
    UNION ALL SELECT 'RETURN','退货结清',30
    UNION ALL SELECT 'ADJUSTMENT','调整结清',40
    UNION ALL SELECT 'REVIEW','调整待核',50
) seed WHERE NOT EXISTS (
    SELECT 1 FROM data_dictionary_item i WHERE i.tenant_key='GLOBAL'
        AND i.dictionary_code='ORDER_SETTLEMENT_METHOD' AND i.dictionary_item_code=seed.code
);
