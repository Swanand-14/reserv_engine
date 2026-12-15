package com.reserv_engine.service;

import com.reserv_engine.dto.RazorpayWebhookEvent;
import com.reserv_engine.entity.PaymentAttempt;
import com.reserv_engine.exception.PaymentVerificationException;
import com.reserv_engine.exception.ResourceConflictException;
import com.reserv_engine.repository.PaymentAttemptRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

@Slf4j
@Service
public class RazorpayWebhookService {

    private final JsonMapper jsonMapper;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final RazorpayPaymentService razorpayPaymentService;
    private final String webhookSecret;

    public RazorpayWebhookService(
            JsonMapper jsonMapper,
            PaymentAttemptRepository paymentAttemptRepository,
            RazorpayPaymentService razorpayPaymentService,
            @Value("${razorpay.webhook-secret:}") String webhookSecret) {
        this.jsonMapper = jsonMapper;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.razorpayPaymentService = razorpayPaymentService;
        this.webhookSecret = webhookSecret;
    }

    public void handle(byte[] rawBody, String signature, String eventId) {
        // 1. Authenticate FIRST, on the raw bytes, before parsing anything.
        if (!RazorpaySignatures.isValidWebhookSignature(rawBody, signature, webhookSecret)) {
            throw new PaymentVerificationException("Invalid webhook signature");
        }

        RazorpayWebhookEvent event;
        try {
            event = jsonMapper.readValue(rawBody, RazorpayWebhookEvent.class);
        } catch (RuntimeException e) {   // Jackson 3 parse errors are unchecked
            // Correctly signed but unreadable: a retry would send the same bytes. Acknowledge.
            log.warn("Razorpay webhook {} has an unreadable body: {}", eventId, e.toString());
            return;
        }

        String type = event.event() == null ? "" : event.event();
        log.info("Razorpay webhook received: event={} id={}", type, eventId);

        switch (type) {
            case "payment.captured" -> onPaymentCaptured(event, eventId);
            case "payment.failed" ->
                // Deliberately NOT terminal: Checkout lets the customer retry on the SAME order,
                // and a failed attempt can even be followed by a successful one. Marking our
                // attempt FAILED would block that later success. The hold's own 5-minute
                // expiry is what frees the seats if they never pay.
                    log.info("Payment failed on webhook {}: no state change, the order stays open", eventId);
            default -> log.debug("Ignoring webhook event type '{}' (id {})", type, eventId);
        }
    }

    private void onPaymentCaptured(RazorpayWebhookEvent event, String eventId) {
        RazorpayWebhookEvent.PaymentEntity payment = event.paymentOrNull();
        if (payment == null || payment.id() == null || payment.orderId() == null) {
            log.warn("payment.captured webhook {} carries no payment/order id", eventId);
            return;
        }

        Optional<PaymentAttempt> found = paymentAttemptRepository.findByRazorpayOrderId(payment.orderId());
        if (found.isEmpty()) {
            // Not an order we created (another integration, a dashboard test event, ...).
            log.warn("payment.captured webhook {} is for unknown order {}", eventId, payment.orderId());
            return;
        }
        PaymentAttempt attempt = found.get();

        if (payment.amount() != RazorpayPaymentService.toPaise(attempt.getAmount())
                || !RazorpayPaymentService.CURRENCY.equals(payment.currency())) {
            log.error("ANOMALY: webhook {} payment {} amount/currency ({} {}) does not match attempt {}; not settling",
                    eventId, payment.id(), payment.amount(), payment.currency(), attempt.getId());
            return;
        }
        if (!"captured".equals(payment.status())) {
            log.warn("payment.captured webhook {} has payment status '{}'; ignoring", eventId, payment.status());
            return;
        }

        try {
            razorpayPaymentService.completeCapturedPayment(attempt.getId(), attempt.getHoldId(), payment.id());
        } catch (ResourceConflictException e) {
            // E.g. the hold expired while the customer paid. A retry cannot fix that, so acknowledge
            // (a non-2xx would only make Razorpay hammer us for 24h). completeCapturedPayment has
            // already logged CAPTURED PAYMENT WITHOUT RESERVATION; the refund hooks in there later.
            log.warn("Webhook {} could not complete payment {}: {}", eventId, payment.id(), e.getMessage());
        }
        // Anything else (DB down, deadlock loser, ...) propagates -> non-2xx -> Razorpay retries. Safe: idempotent.
    }
}