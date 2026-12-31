-- 归店订单只参与门店首末交易和合作展示，不进入归属周期的成交事实。
ALTER TABLE crm_store_summary
    ADD COLUMN linked_first_order_at DATETIME(6) NULL COMMENT '已归店的有效订单最早时间',
    ADD COLUMN linked_last_order_at DATETIME(6) NULL COMMENT '已归店的有效订单最近时间';
