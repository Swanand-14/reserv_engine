package com.reserv_engine.service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Two DIFFERENT Razorpay signatures, two DIFFERENT secrets. Mixing them up is a classic bug.
 *
 * Checkout payment signature : HMAC_SHA256(order_id + "|" + payment_id), key = API key SECRET
 * Webhook signature          : HMAC_SHA256(raw request body),            key = WEBHOOK secret
 */
public final class RazorpaySignatures {

    private RazorpaySignatures() {
    }

    public static boolean isValidPaymentSignature(
            String orderId, String paymentId, String signature, String keySecret) {
        if (orderId == null || paymentId == null || signature == null
                || keySecret == null || keySecret.isBlank()) {
            return false;
        }
        return matches(hmacSha256Hex((orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8), keySecret),
                signature);
    }

    /** rawBody must be the EXACT bytes received: re-serialising parsed JSON changes them and breaks the HMAC. */
    public static boolean isValidWebhookSignature(byte[] rawBody, String signature, String webhookSecret) {
        if (rawBody == null || signature == null || webhookSecret == null || webhookSecret.isBlank()) {
            return false;
        }
        return matches(hmacSha256Hex(rawBody, webhookSecret), signature);
    }

    // constant-time comparison: does not leak how many leading characters matched
    private static boolean matches(String expectedHex, String providedHex) {
        return MessageDigest.isEqual(
                expectedHex.getBytes(StandardCharsets.UTF_8),
                providedHex.getBytes(StandardCharsets.UTF_8));
    }

    private static String hmacSha256Hex(byte[] data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}