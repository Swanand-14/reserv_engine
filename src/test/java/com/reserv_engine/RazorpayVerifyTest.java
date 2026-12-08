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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RazorpayVerifyTest extends AbstractIntegrationTest {

    private static final BigDecimal PRICE = new BigDecimal("250.00");
    private static final long PRICE_PAISE = 25000L;
    private static final String TEST_SECRET = "dummy-key-secret-for-tests";   // = AbstractIntegrationTest value

    @MockitoBean
    private RazorpayClient razorpayClient;

    @Autowired
    private JdbcTemplate jdbc;

    private String token;
    private String userId;
    private String holdId;
    private String orderId;

    @BeforeEach
    void loginAndCreateOrder() {
        String email = "rzp-verify-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(email, "password123");
        token = login(email, "password123");
        userId = currentUserId(token);

        when(razorpayClient.createOrder(anyLong(), anyString(), anyString()))
                .thenAnswer(inv -> new RazorpayClient.RazorpayOrder(
                        "order_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        inv.getArgument(0, Long.class), "INR", "created"));

        holdId = seedHold(userId, PRICE, false);
        orderId = (String) post("/api/v1/payments/razorpay/order",
                "{\"holdId\":\"" + holdId + "\"}", token).getBody().get("razorpayOrderId");
    }

    // ----------------------------------------------------------------- helpers

    @SuppressWarnings({"rawtypes", "unchecked"})
    private ResponseEntity<Map> post(String path, String body, String cookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, cookie);
        return restTemplate.exchange(baseUrl() + path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    // named callVerify, NOT verify: a method named verify here would shadow Mockito's static verify
    private ResponseEntity<Map> callVerify(String order, String payment, String signature, String cookie) {
        return post("/api/v1/payments/razorpay/verify", """
                {"razorpayOrderId":"%s","razorpayPaymentId":"%s","razorpaySignature":"%s"}
                """.formatted(order, payment, signature), cookie);
    }

    // an INDEPENDENT HMAC implementation, so the test checks the production code instead of mirroring it
    private static String sign(String order, String payment) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((order + "|" + payment).getBytes(StandardCharsets.UTF_8)));
    }

    private void razorpaySays(String paymentId, String forOrder, long amountPaise, String status) {
        when(razorpayClient.fetchPayment(paymentId))
                .thenReturn(new RazorpayClient.RazorpayPayment(paymentId, forOrder, amountPaise, "INR", status));
    }

    private String attemptStatus() {
        return jdbc.queryForObject(
                "SELECT status FROM payment_attempt WHERE razorpay_order_id = ?", String.class, orderId);
    }

    private int reservationCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM reservation WHERE hold_id = ?", Integer.class, holdId);
    }

    private String freshPaymentId() {
        return "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    }

    // ------------------------------------------------------------------- tests

    @Test
    void validCapturedPayment_settlesTheAttempt_andConfirmsTheReservation() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "captured");

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(((Map<?, ?>) response.getBody().get("reservation")).get("status")).isEqualTo("CONFIRMED");

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, razorpay_payment_id FROM payment_attempt WHERE razorpay_order_id = ?", orderId);
        assertThat(row.get("status")).isEqualTo("SUCCESS");
        assertThat(row.get("razorpay_payment_id")).isEqualTo(pay);
        assertThat(reservationCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM hold WHERE id = ?", String.class, holdId))
                .isEqualTo("CONSUMED");
        assertThat(jdbc.queryForObject("""
                SELECT rl.locked_price FROM reservation_line rl
                JOIN reservation r ON r.id = rl.reservation_id WHERE r.hold_id = ?
                """, BigDecimal.class, holdId)).isEqualByComparingTo(PRICE);
    }

    @Test
    void badSignature_isRejected_beforeRazorpayIsEvenAsked() {
        String pay = freshPaymentId();

        ResponseEntity<Map> response = callVerify(orderId, pay, "deadbeef", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(razorpayClient, never()).fetchPayment(anyString());
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();
    }

    @Test
    void signatureForADifferentPaymentId_isRejected() throws Exception {
        String realPay = freshPaymentId();
        String otherPay = freshPaymentId();

        // valid signature, but for otherPay; the client claims realPay
        ResponseEntity<Map> response = callVerify(orderId, realPay, sign(orderId, otherPay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void paymentOfADifferentAmount_isRejected() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, 100L, "captured");   // Razorpay says Rs 1, not Rs 250

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();
    }

    @Test
    void paymentBelongingToADifferentOrder_isRejected() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, "order_someOtherOrder", PRICE_PAISE, "captured");

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void authorizedButNotYetCaptured_returnsProcessing_andLaterCaptureCompletesIt() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "authorized");

        ResponseEntity<Map> first = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().get("status")).isEqualTo("PROCESSING");
        assertThat(first.getBody().get("reservation")).isNull();
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();

        razorpaySays(pay, orderId, PRICE_PAISE, "captured");   // Razorpay captures a moment later
        ResponseEntity<Map> second = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(second.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(attemptStatus()).isEqualTo("SUCCESS");
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void failedPayment_isRejected_andNothingChanges() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "failed");

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(attemptStatus()).isEqualTo("PENDING");
        assertThat(reservationCount()).isZero();
    }

    @Test
    void verifyingTwice_isIdempotent_oneReservation() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "captured");

        ResponseEntity<Map> first = callVerify(orderId, pay, sign(orderId, pay), token);
        ResponseEntity<Map> second = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((Map<?, ?>) second.getBody().get("reservation")).get("id"))
                .isEqualTo(((Map<?, ?>) first.getBody().get("reservation")).get("id"));
        assertThat(reservationCount()).isEqualTo(1);
    }

    @Test
    void tenConcurrentVerifications_produceExactlyOneReservation() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "captured");
        String signature = sign(orderId, pay);
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                go.await();
                return callVerify(orderId, pay, signature, token);
            }));
        }
        ready.await();
        go.countDown();

        for (Future<ResponseEntity<Map>> f : futures) {
            ResponseEntity<Map> r = f.get(30, TimeUnit.SECONDS);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(r.getBody().get("status")).isEqualTo("CONFIRMED");
        }
        executor.shutdown();

        assertThat(reservationCount()).isEqualTo(1);
        assertThat(attemptStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void holdThatExpiredBeforeVerification_isNotConfirmed() throws Exception {
        String pay = freshPaymentId();
        razorpaySays(pay, orderId, PRICE_PAISE, "captured");
        // the 5 minutes ran out while the customer was paying
        jdbc.update("UPDATE hold SET created_at = ?, expires_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(2), LocalDateTime.now().minusHours(1), holdId);

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(reservationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM hold WHERE id = ?", String.class, holdId))
                .isNotEqualTo("CONSUMED");
        // NOTE: the attempt is SUCCESS (money was captured) with no reservation.
        // Issuing the refund for exactly this case is a later step.
    }

    @Test
    void someoneElsesOrder_isForbidden_andRazorpayIsNeverAsked() throws Exception {
        String otherEmail = "rzp-verify-other-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(otherEmail, "password123");
        String otherToken = login(otherEmail, "password123");
        String pay = freshPaymentId();

        ResponseEntity<Map> response = callVerify(orderId, pay, sign(orderId, pay), otherToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(razorpayClient, never()).fetchPayment(anyString());
        assertThat(attemptStatus()).isEqualTo("PENDING");
    }

    @Test
    void unknownOrder_isNotFound() throws Exception {
        String pay = freshPaymentId();

        ResponseEntity<Map> response = callVerify("order_doesNotExist", pay, sign("order_doesNotExist", pay), token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        verify(razorpayClient, never()).fetchPayment(anyString());
    }
}