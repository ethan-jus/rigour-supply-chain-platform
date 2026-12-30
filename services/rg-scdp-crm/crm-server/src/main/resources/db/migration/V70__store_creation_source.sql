-- 建档来源不随坐标、归属、补绑外部身份或后续人工关联发生变化。
ALTER TABLE crm_store_master
    ADD COLUMN creation_source VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN'
    COMMENT '首次建档来源 AMAP/TIANDITU/MANUAL/UNKNOWN';

-- 只采用能证明实际建档的事件，不能根据当前的 POI 绑定推断。
UPDATE crm_store_master s
JOIN crm_store_event e ON e.tenant_id=s.tenant_id AND e.store_id=s.id
SET s.creation_source='AMAP'
WHERE e.object_type='STORE' AND e.event_type='AMAP_ADMITTED'
  AND e.object_id=s.id AND s.creation_source='UNKNOWN';

-- 历史提报即使由系统自动核验，也属于手动录入。明确排除审核时关联现有档案的情况。
UPDATE crm_store_master s
JOIN crm_store_event e ON e.tenant_id=s.tenant_id AND e.store_id=s.id
SET s.creation_source='MANUAL'
WHERE e.object_type='LEAD' AND e.event_type='APPROVED' AND s.creation_source='UNKNOWN'
  AND (JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.rule'))='AMAP_SIGN_V2'
       OR (JSON_TYPE(JSON_EXTRACT(e.after_data,'$.command.existingStoreId'))='NULL'
           AND JSON_UNQUOTE(JSON_EXTRACT(e.after_data,'$.command.approve'))='true'));
