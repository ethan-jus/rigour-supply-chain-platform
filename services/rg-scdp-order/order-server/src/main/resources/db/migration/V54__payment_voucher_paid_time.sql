-- 原图付款时间，UTC存储；不回填系统回款时间、不影响业绩期间。
ALTER TABLE order_payment_voucher_transaction ADD COLUMN voucher_paid_time DATETIME(6) NULL;
