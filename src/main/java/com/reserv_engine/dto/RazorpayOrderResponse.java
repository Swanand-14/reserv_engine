package com.reserv_engine.dto;

public record RazorpayOrderResponse(
        String paymentAttemptId,
        String razorpayOrderId,
        String keyId,
        long amount,
        String currency
) {}