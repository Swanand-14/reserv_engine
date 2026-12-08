package com.reserv_engine.service;

import com.reserv_engine.core.domain.HoldStatus;
import com.reserv_engine.core.domain.PaymentAttemptStatus;
import com.reserv_engine.dto.RazorpayOrderResponse;
import com.reserv_engine.entity.Hold;
import com.reserv_engine.entity.PaymentAttempt;
import com.reserv_engine.exception.ResourceConflictException;
import com.reserv_engine.exception.ResourceNotFoundException;
import com.reserv_engine.repository.HoldRepository;
import com.reserv_engine.repository.PaymentAttemptRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.reserv_engine.dto.ConfirmReservationRequest;
import com.reserv_engine.dto.RazorpayVerifyResponse;
import com.reserv_engine.exception.PaymentVerificationException;
import lombok.extern.slf4j.Slf4j;
import java.math.BigDecimal;
@Slf4j
@Service
public class RazorpayPaymentService {

    static final String CURRENCY = "INR";

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final HoldRepository holdRepository;
    private final HoldPricingService holdPricingService;
    private final RazorpayClient razorpayClient;
    private final ReservationService reservationService;
    private final String keyId;
    private final String keySecret;

    public RazorpayPaymentService(
            PaymentAttemptRepository paymentAttemptRepository,
            HoldRepository holdRepository,
            HoldPricingService holdPricingService,
            RazorpayClient razorpayClient,
            ReservationService reservationService,
            @Value("${razorpay.key-id:}") String keyId,
            @Value("${razorpay.key-secret:}") String keySecret) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.holdRepository = holdRepository;
        this.holdPricingService = holdPricingService;
        this.razorpayClient = razorpayClient;
        this.reservationService = reservationService;
        this.keyId = keyId;
        this.keySecret = keySecret;
    }

    @Transactional
    public RazorpayOrderResponse createOrder(String holdId) {
        Hold hold = holdRepository.findByIdForUpdate(holdId)
                .orElseThrow(() -> new ResourceNotFoundException("Hold not found: " + holdId));

        if (hold.getStatus() != HoldStatus.ACTIVE) {
            throw new ResourceConflictException(
                    "Hold is not ACTIVE, cannot create payment order: " + hold.getId()
                            + " (status=" + hold.getStatus() + ")");
        }
        if (hold.isExpired()) {
            throw new ResourceConflictException(
                    "Hold has expired, cannot create payment order: " + hold.getId());
        }
        paymentAttemptRepository.findByHoldIdAndStatus(hold.getId(), PaymentAttemptStatus.SUCCESS)
                .ifPresent(success -> {
                    throw new ResourceConflictException(
                            "Hold already has a successful payment: " + hold.getId());
                });

        String idempotencyKey = "razorpay-" + hold.getId();
        var existing = paymentAttemptRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return toResponse(existing.get());
        }

        BigDecimal amount = holdPricingService.price(hold).total();
        long amountPaise = toPaise(amount);

        PaymentAttempt attempt = new PaymentAttempt(hold.getId(), idempotencyKey, amount);
        RazorpayClient.RazorpayOrder order =
                razorpayClient.createOrder(amountPaise, CURRENCY, hold.getId());
        attempt.attachRazorpayOrder(order.id());

        return toResponse(paymentAttemptRepository.save(attempt));
    }

    private RazorpayOrderResponse toResponse(PaymentAttempt attempt) {
        return new RazorpayOrderResponse(
                attempt.getId(),
                attempt.getRazorpayOrderId(),
                keyId,
                toPaise(attempt.getAmount()),
                CURRENCY);
    }

    private static long toPaise(BigDecimal amount) {
        return amount.movePointRight(2).longValueExact();
    }
    public String holdIdForOrder(String orderId) {
        return paymentAttemptRepository.findHoldIdByRazorpayOrderId(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("No payment order found: " + orderId));
    }

    public RazorpayVerifyResponse verifyPayment(String orderId, String paymentId, String signature) {
        PaymentAttempt attempt = paymentAttemptRepository.findByRazorpayOrderId(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("No payment order found: " + orderId));
        // From here on use OUR stored order id, never the client's copy.
        String storedOrderId = attempt.getRazorpayOrderId();

        // 1. Signature: proves the order/payment pair came from Razorpay.
        if (!RazorpaySignatures.isValidPaymentSignature(storedOrderId, paymentId, signature, keySecret)) {
            throw new PaymentVerificationException("Invalid payment signature");
        }

        // 2. Ask Razorpay what really happened.
        RazorpayClient.RazorpayPayment payment = razorpayClient.fetchPayment(paymentId);
        if (!storedOrderId.equals(payment.orderId())
                || payment.amount() != toPaise(attempt.getAmount())
                || !CURRENCY.equals(payment.currency())) {
            throw new ResourceConflictException("Payment does not match the order: " + paymentId);
        }

        String status = payment.status() == null ? "" : payment.status();
        if ("created".equals(status) || "authorized".equals(status)) {
            // Not money-in-hand yet. Do NOT confirm; the capture webhook finishes this later.
            return new RazorpayVerifyResponse("PROCESSING", null);
        }
        if (!"captured".equals(status)) {
            throw new ResourceConflictException("Payment was not successful (status=" + status + ")");
        }

        // 3. Settle + confirm.
        return completeCapturedPayment(attempt.getId(), attempt.getHoldId(), paymentId);
    }

    public RazorpayVerifyResponse completeCapturedPayment(String attemptId, String holdId, String paymentId) {
        // Atomic PENDING -> SUCCESS. 1 = we won; 0 = someone already did (or it is not PENDING).
        int updated = paymentAttemptRepository.markCaptured(attemptId, paymentId);
        if (updated == 0 && !paymentAttemptRepository.existsByIdAndStatusAndRazorpayPaymentId(
                attemptId, PaymentAttemptStatus.SUCCESS, paymentId)) {
            log.error("Payment {} cannot settle attempt {}: attempt is not PENDING and not settled by this payment",
                    paymentId, attemptId);
            throw new ResourceConflictException("Payment attempt cannot be completed: " + attemptId);
        }

        try {
            return new RazorpayVerifyResponse("CONFIRMED",
                    reservationService.confirm(new ConfirmReservationRequest(holdId)));
        } catch (ResourceConflictException e) {
            // Money was captured but the booking could not be completed (hold expired,
            // released, ...). The refund for this case is added in a later step.
            log.error("CAPTURED PAYMENT WITHOUT RESERVATION: attempt={} hold={} payment={} reason={}",
                    attemptId, holdId, paymentId, e.getMessage());
            throw e;
        }
    }
}