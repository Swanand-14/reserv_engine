package com.reserv_engine;

import com.reserv_engine.exception.PaymentGatewayException;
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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RazorpayOrderCreationTest extends AbstractIntegrationTest {

    private static final BigDecimal PRICE = new BigDecimal("250.00");

    @MockitoBean
    private RazorpayClient razorpayClient;

    @Autowired
    private JdbcTemplate jdbc;

    private String token;
    private String userId;

    @BeforeEach
    void loginAndStub() {
        String email = "rzp-order-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(email, "password123");
        token = login(email, "password123");
        userId = currentUserId(token);
        stubRazorpayOrders();
    }

    private void stubRazorpayOrders() {
        when(razorpayClient.createOrder(anyLong(), anyString(), anyString()))
                .thenAnswer(inv -> new RazorpayClient.RazorpayOrder(
                        "order_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14),
                        inv.getArgument(0, Long.class),
                        "INR",
                        "created"));
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> createOrder(String holdId, String cookie, String extraJson) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, cookie);
        String body = "{\"holdId\":\"" + holdId + "\"" + extraJson + "}";
        return restTemplate.exchange(baseUrl() + "/api/v1/payments/razorpay/order",
                HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private int attemptCount(String holdId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_attempt WHERE hold_id = ?", Integer.class, holdId);
    }

    @Test
    void createsOrder_forServerComputedAmountInPaise_ignoringClientAmount() {
        String holdId = seedHold(userId, PRICE, false);

        ResponseEntity<Map> response = createOrder(holdId, token, ",\"amount\":1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<?, ?> body = response.getBody();
        assertThat(body.get("amount")).isEqualTo(25000);
        assertThat(body.get("currency")).isEqualTo("INR");
        assertThat(body.get("keyId")).isEqualTo("rzp_test_dummykeyid");
        assertThat(body.get("razorpayOrderId").toString()).startsWith("order_");
        assertThat(body.containsKey("keySecret")).isFalse();

        verify(razorpayClient).createOrder(eq(25000L), eq("INR"), eq(holdId));

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status, amount, razorpay_order_id FROM payment_attempt WHERE hold_id = ?", holdId);
        assertThat(row.get("status")).isEqualTo("PENDING");
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(PRICE);
        assertThat(row.get("razorpay_order_id")).isEqualTo(body.get("razorpayOrderId"));
    }

    @Test
    void secondCall_reusesTheSameOrder_razorpayCalledOnce() {
        String holdId = seedHold(userId, PRICE, false);

        Map<?, ?> first = createOrder(holdId, token, "").getBody();
        Map<?, ?> second = createOrder(holdId, token, "").getBody();

        assertThat(second.get("razorpayOrderId")).isEqualTo(first.get("razorpayOrderId"));
        assertThat(second.get("paymentAttemptId")).isEqualTo(first.get("paymentAttemptId"));
        assertThat(attemptCount(holdId)).isEqualTo(1);
        verify(razorpayClient, times(1)).createOrder(anyLong(), anyString(), anyString());
    }

    @Test
    void concurrentCalls_createExactlyOneOrder() throws Exception {
        String holdId = seedHold(userId, PRICE, false);
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<Map>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                go.await();
                return createOrder(holdId, token, "");
            }));
        }
        ready.await();
        go.countDown();

        Set<Object> orderIds = new HashSet<>();
        for (Future<ResponseEntity<Map>> f : futures) {
            ResponseEntity<Map> r = f.get(20, TimeUnit.SECONDS);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
            orderIds.add(r.getBody().get("razorpayOrderId"));
        }
        executor.shutdown();

        assertThat(orderIds).hasSize(1);
        assertThat(attemptCount(holdId)).isEqualTo(1);
        verify(razorpayClient, times(1)).createOrder(anyLong(), anyString(), anyString());
    }

    @Test
    void expiredHold_isRejected_withoutCallingRazorpay() {
        String holdId = seedHold(userId, PRICE, true);

        ResponseEntity<Map> response = createOrder(holdId, token, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(attemptCount(holdId)).isZero();
        verifyNoInteractions(razorpayClient);
    }

    @Test
    void holdThatAlreadyHasASuccessfulPayment_isRejected() {
        String holdId = seedHold(userId, PRICE, false);
        jdbc.update("""
                INSERT INTO payment_attempt (id, hold_id, idempotency_key, status, amount, created_at, version)
                VALUES (?, ?, ?, 'SUCCESS', 250.00, NOW(), 0)
                """, UUID.randomUUID().toString(), holdId, "paid-" + holdId);

        ResponseEntity<Map> response = createOrder(holdId, token, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verifyNoInteractions(razorpayClient);
    }

    @Test
    void unpricedPool_isRejected_withoutCallingRazorpay() {
        String holdId = seedHold(userId, null, false);

        ResponseEntity<Map> response = createOrder(holdId, token, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(attemptCount(holdId)).isZero();
        verifyNoInteractions(razorpayClient);
    }

    @Test
    void razorpayFailure_returns502_persistsNothing_andALaterRetrySucceeds() {
        String holdId = seedHold(userId, PRICE, false);
        reset(razorpayClient);
        when(razorpayClient.createOrder(anyLong(), anyString(), anyString()))
                .thenThrow(new PaymentGatewayException("Could not reach Razorpay to create the order"));

        ResponseEntity<Map> failed = createOrder(holdId, token, "");

        assertThat(failed.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(attemptCount(holdId)).isZero();

        reset(razorpayClient);
        stubRazorpayOrders();
        ResponseEntity<Map> retry = createOrder(holdId, token, "");

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attemptCount(holdId)).isEqualTo(1);
    }

    @Test
    void someoneElsesHold_isForbidden() {
        String otherEmail = "rzp-other-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(otherEmail, "password123");
        String otherUserId = currentUserId(login(otherEmail, "password123"));
        String othersHold = seedHold(otherUserId, PRICE, false);

        ResponseEntity<Map> response = createOrder(othersHold, token, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(razorpayClient);
    }
}