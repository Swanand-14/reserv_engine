package com.reserv_engine.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The slice of Razorpay's webhook JSON we use:
 * { "event": "payment.captured",
 *   "payload": { "payment": { "entity": { "id", "order_id", "amount", "currency", "status" } } } }
 * ignoreUnknown on every level: Razorpay sends far more than this, and may add fields.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RazorpayWebhookEvent(String event, Payload payload) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Payload(PaymentWrapper payment) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PaymentWrapper(PaymentEntity entity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PaymentEntity(
            String id,
            @JsonProperty("order_id") String orderId,
            long amount,
            String currency,
            String status) {
    }

    /** The payment object, or null for events that carry none. */
    public PaymentEntity paymentOrNull() {
        if (payload == null || payload.payment() == null) {
            return null;
        }
        return payload.payment().entity();
    }
}