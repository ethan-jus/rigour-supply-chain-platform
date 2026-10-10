-- Preserve the precision actually printed on the payment evidence; null is legacy SECOND.
ALTER TABLE order_payment_voucher_transaction ADD COLUMN voucher_paid_time_precision VARCHAR(8) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL;
