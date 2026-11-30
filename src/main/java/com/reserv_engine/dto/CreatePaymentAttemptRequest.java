package com.reserv_engine.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * [Engine] Request to attempt payment against a Hold.
 *
 * There is deliberately NO amount field: the amount is always computed
 * server-side from the Hold (HoldPricingService). Older clients that still
 * send "amount" are tolerated (ignoreUnknown) but the value is never read.
 *
 * simulateSuccess exists ONLY because there is no real payment gateway
 * wired in yet — it's how the caller tells this mock step what outcome to
 * record. It is replaced by real gateway verification in the Razorpay
 * integration and must not survive into a production build.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CreatePaymentAttemptRequest(
        String holdId,
        String idempotencyKey,
        boolean simulateSuccess
) {
}
