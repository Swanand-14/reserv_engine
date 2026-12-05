ALTER TABLE `payment_attempt`
    ADD COLUMN `razorpay_order_id` varchar(64) NULL AFTER `amount`,
    ADD UNIQUE KEY `uq_payment_attempt_razorpay_order_id` (`razorpay_order_id`);