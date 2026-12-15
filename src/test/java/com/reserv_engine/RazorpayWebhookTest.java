package com.reserv_engine;

import com.reserv_engine.service.RazorpayClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class RazorpayWebhookTest extends AbstractIntegrationTest {

    private static final BigDecimal PRICE = new BigDecimal("250.00");
    private static final long PRICE_PAISE = 25000L;
    private static final String WEBHOOK_SECRET = "dummy-webhook-secret-for-tests";
    private static final String KEY_SECRET = "dummy-key-secret-for-tests";

    @MockitoBean
    private RazorpayClient razorpayClient;

    @Autowired
    private JdbcTemplate jdbc;

    private String token;
    private String holdId;
    private String orderId;

    @BeforeEach
    void createOrder() {
        String email = "rzp-hook-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(email, "password123");
        token = login(email, "password123");
        String userId = currentUserId(token);

        when(razorpayClient.createOrder(anyLong(), anyString(), anyString()))
                .thenAnswer(inv -> new RazorpayClient.RazorpayOrder(
                        "order_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        inv.getArgument(0, Long.class), "INR", "created"));

        holdId = seedHold(userId, PRICE, false);
        orderId = (String) postWithCookie("/api/v1/payments/razorpay/order",
                "{\"holdId\":\"" + holdId + "\"}").getBody().get("razorpayOrderId");
    }

    // ----------------------------------------------------------------- helpers

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ResponseEntity<Map> postWithCookie(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, token);
        return restTemplate.exchange(baseUrl() + path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private static String hmac(String data, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    /** Sends a webhook the way Razorpay does: raw JSON body, signature + event id headers, NO cookie. */
    private ResponseEntity<String> webhook(String body, String signature, String eventId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (signature != null) {
            headers.add("X-Razorpay-Signature", signature);
        }
        if (eventId != null) {
            headers.add("X-Razorpay-Event-Id", eventId);
        }
        return restTemplate.exchange(baseUrl() + "/api/v1/webhooks/razorpay",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> signedWebhook(String body, String eventId) throws Exception {
        return webhook(body, hmac(body, WEBHOOK_SECRET), eventId);
    }

    private String paymentEvent(String eventType, String paymentId, String forOrder, long amount, String status) {
        return """
                {"entity":"event","account_id":"acc_test","event":"%s","contains":["payment"],
                 "payload":{"payment":{"entity":{"id":"%s","entity":"payment","amount":%d,"currency":"INR",
                 "status":"%s","order_id":"%s","method":"upi"}}},"created_at":1700000000}
                """.formatted(eventType, paymentId, amount, status, forOrder);
    }

    private String capturedEvent(String paymentId) {
        return paymentEvent("payment.captured", paymentId, orderId, PRICE_PAISE, "captured");
    }

    private String freshPaymentId() {
        return "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    private String freshEventId() {
        return "evt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    private String attemptStatus() {
        return jdbc.queryForObject(
                "SELECT status FROM payment_attempt WHERE razorpay_order_id = ?", String.class, orderId);
    }

    private int reservationCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM reservation WHERE hold_id = ?", Integer.class, holdId);
    }

    // ------------------------------------------------------------------- tests

    @Test
    void capturedWebhook_confirmsTheReservation_withoutAnyBrowserCall() throws Exception {
        String pay = freshPaymentId();

        ResponseEntity<String> response = signedWebhook(capturedEvent(pay), freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, razorpay_payment_id FROM payment_attempt WHERE razorpay_order_id = ?", orderId);
        assertThat(row.get("status")).isEqualTo("SUCCESS");
        assertThat(row.get("razorpay_payment_id")).isEqualTo(pay);
        assertThat(reservationCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM hold WHERE id = ?", String.class, holdId))
                .isEqualTo("CONSUMED");
    }

    @Test
    void invalidOrMissingSignature_isRejected_andNothingChanges() throws Exception {
        String body = capturedEvent(freshPaymentId());

        assertThat(webhook(body, "deadbeef", freshEventId()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(webhook(body, null, freshEventId()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();
    }

    @Test
    void signedWithTheApiKeySecret_insteadOfTheWebhookSecret_isRejected() throws Exception {
        String body = capturedEvent(freshPaymentId());

        // the classic mix-up: two different secrets
        ResponseEntity<String> response = webhook(body, hmac(body, KEY_SECRET), freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void bodyTamperedAfterSigning_isRejected() throws Exception {
        String original = capturedEvent(freshPaymentId());
        String signature = hmac(original, WEBHOOK_SECRET);
        String tampered = original.replace("\"amount\":25000", "\"amount\":100");

        ResponseEntity<String> response = webhook(tampered, signature, freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void sameEventDeliveredTwice_isHarmless_oneReservation() throws Exception {
        String body = capturedEvent(freshPaymentId());
        String eventId = freshEventId();

        ResponseEntity<String> first = signedWebhook(body, eventId);
        ResponseEntity<String> second = signedWebhook(body, eventId);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void tenConcurrentDeliveriesOfTheSameEvent_produceExactlyOneReservation() throws Exception {
        String body = capturedEvent(freshPaymentId());
        String eventId = freshEventId();
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                go.await();
                return signedWebhook(body, eventId);
            }));
        }
        ready.await();
        go.countDown();

        for (Future<ResponseEntity<String>> f : futures) {
            assertThat(f.get(30, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        executor.shutdown();

        assertThat(reservationCount()).isEqualTo(1);
        assertThat(attemptStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void webhookFirst_thenTheBrowsersVerify_returnsTheSameReservation() throws Exception {
        String pay = freshPaymentId();
        signedWebhook(capturedEvent(pay), freshEventId());   // browser was slow/offline; webhook wins

        when(razorpayClient.fetchPayment(pay)).thenReturn(
                new RazorpayClient.RazorpayPayment(pay, orderId, PRICE_PAISE, "INR", "captured"));
        String browserSignature = hmac(orderId + "|" + pay, KEY_SECRET);
        ResponseEntity<Map> verify = postWithCookie("/api/v1/payments/razorpay/verify", """
                {"razorpayOrderId":"%s","razorpayPaymentId":"%s","razorpaySignature":"%s"}
                """.formatted(orderId, pay, browserSignature));

        assertThat(verify.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(verify.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void browserSawOnlyAuthorized_thenTheCaptureWebhookCompletesIt() throws Exception {
        String pay = freshPaymentId();
        when(razorpayClient.fetchPayment(pay)).thenReturn(
                new RazorpayClient.RazorpayPayment(pay, orderId, PRICE_PAISE, "INR", "authorized"));
        ResponseEntity<Map> verify = postWithCookie("/api/v1/payments/razorpay/verify", """
                {"razorpayOrderId":"%s","razorpayPaymentId":"%s","razorpaySignature":"%s"}
                """.formatted(orderId, pay, hmac(orderId + "|" + pay, KEY_SECRET)));
        assertThat(verify.getBody().get("status")).isEqualTo("PROCESSING");
        assertThat(reservationCount()).isZero();

        signedWebhook(capturedEvent(pay), freshEventId());

        assertThat(attemptStatus()).isEqualTo("SUCCESS");
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void failedPaymentEvent_changesNothing_andALaterSuccessOnTheSameOrderStillWorks() throws Exception {
        String failedPay = freshPaymentId();
        ResponseEntity<String> failed = signedWebhook(
                paymentEvent("payment.failed", failedPay, orderId, PRICE_PAISE, "failed"), freshEventId());

        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();

        // the customer retries inside Checkout and succeeds on the same order
        ResponseEntity<String> success = signedWebhook(capturedEvent(freshPaymentId()), freshEventId());

        assertThat(success.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attemptStatus()).isEqualTo("SUCCESS");
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void capturedForAnUnknownOrder_isAcknowledged_andIgnored() throws Exception {
        String body = paymentEvent("payment.captured", freshPaymentId(), "order_notOurs", PRICE_PAISE, "captured");

        ResponseEntity<String> response = signedWebhook(body, freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void capturedWithAnAmountThatDoesNotMatch_isAcknowledged_butNeverSettles() throws Exception {
        String body = paymentEvent("payment.captured", freshPaymentId(), orderId, 100L, "captured");

        ResponseEntity<String> response = signedWebhook(body, freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();
    }

    @Test
    void capturedAfterTheHoldExpired_isAcknowledged_withoutARetryStorm_andCreatesNoReservation() throws Exception {
        jdbc.update("UPDATE hold SET created_at = ?, expires_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(2), LocalDateTime.now().minusHours(1), holdId);

        ResponseEntity<String> response = signedWebhook(capturedEvent(freshPaymentId()), freshEventId());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);   // 2xx: retrying cannot fix an expired hold
        assertThat(reservationCount()).isZero();
        // NOTE: money was captured, attempt is SUCCESS, no reservation. The refund is a later step.
    }

    @Test
    void unrelatedEventTypesAndSignedGarbage_areAcknowledged() throws Exception {
        assertThat(signedWebhook(paymentEvent("order.paid", freshPaymentId(), orderId, PRICE_PAISE, "captured"),
                freshEventId()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(signedWebhook("this is not json", freshEventId()).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(attemptStatus()).isEqualTo("PENDING");
    }
}