ALTER TABLE `payment_attempt`
    ADD COLUMN `razorpay_payment_id` varchar(64) NULL AFTER `razorpay_order_id`,
    ADD UNIQUE KEY `uq_payment_attempt_razorpay_payment_id` (`razorpay_payment_id`);