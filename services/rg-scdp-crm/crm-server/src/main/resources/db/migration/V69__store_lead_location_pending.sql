-- 只标记新提报的地图核验缺口。现有门店、打卡和拜访不回填、不改动。
ALTER TABLE crm_store_lead
    ADD COLUMN location_pending BOOLEAN NOT NULL DEFAULT FALSE COMMENT '提报时坐标与地区待人工核验';
