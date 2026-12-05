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

import java.math.BigDecimal;

@Service
public class RazorpayPaymentService {

    static final String CURRENCY = "INR";

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final HoldRepository holdRepository;
    private final HoldPricingService holdPricingService;
    private final RazorpayClient razorpayClient;
    private final String keyId;

    public RazorpayPaymentService(
            PaymentAttemptRepository paymentAttemptRepository,
            HoldRepository holdRepository,
            HoldPricingService holdPricingService,
            RazorpayClient razorpayClient,
            @Value("${razorpay.key-id:}") String keyId) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.holdRepository = holdRepository;
        this.holdPricingService = holdPricingService;
        this.razorpayClient = razorpayClient;
        this.keyId = keyId;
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
}