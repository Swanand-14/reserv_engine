package com.reserv_engine.booking;

import com.reserv_engine.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 0 regression tests: the client must have no influence on what a
 * payment is taken for or what price gets locked onto a reservation.
 *
 * Holds are seeded with raw SQL (same approach as the concurrency suite) on a
 * COUNTER_BASED pool, so the price source under test is the real
 * TicketTierPoolPriceResolver (via AbstractIntegrationTest.seedTier), not a stub.
 */
class PaymentPricingSecurityTest extends AbstractIntegrationTest {

    private static final BigDecimal REAL_PRICE = new BigDecimal("250.00");

    @Autowired
    private JdbcTemplate jdbc;

    private String token;
    private String userId;

    @BeforeEach
    void login() {
        String email = "pricing-" + UUID.randomUUID() + "@example.com";
        signupAndLogin(email, "password123");
        token = login(email, "password123");
        userId = currentUserId(token);
    }

    /** One ACTIVE hold, one COUNTER_BASED line of qty 1; priced via a TicketTier unless priceOrNull is null. */
    private String seedHold(BigDecimal priceOrNull, boolean withLine) {
        String windowId = UUID.randomUUID().toString();
        String poolId = UUID.randomUUID().toString();
        String holdId = UUID.randomUUID().toString();

        jdbc.update("""
                INSERT INTO availability_window (id, owner_id, start_time, end_time, created_at)
                VALUES (?, 'test-owner', NOW(), NOW() + INTERVAL 1 DAY, NOW())
                """, windowId);
        jdbc.update("""
                INSERT INTO resource_pool
                    (id, availability_window_id, owner_id, pool_mode, total_capacity, remaining_capacity, version, created_at)
                VALUES (?, ?, 'test-owner', 'COUNTER_BASED', 10, 9, 0, NOW())
                """, poolId, windowId);
        jdbc.update("""
                INSERT INTO hold (id, holder_id, status, idempotency_key, created_at, expires_at, version)
                VALUES (?, ?, 'ACTIVE', ?, ?, ?, 0)
                """, holdId, userId, "pricing-hold-" + holdId, LocalDateTime.now(), LocalDateTime.now().plusHours(1));
        if (withLine) {
            jdbc.update("""
                    INSERT INTO hold_line (id, hold_id, resource_pool_id, resource_unit_id, quantity)
                    VALUES (?, ?, ?, NULL, 1)
                    """, UUID.randomUUID().toString(), holdId, poolId);
        }
        if (priceOrNull != null) {
            seedTier(poolId, priceOrNull);
        }
        return holdId;
    }

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, token);
        return restTemplate.postForEntity(baseUrl() + path, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> pay(String holdId, String key, String extraJson) {
        return post("/api/v1/payment-attempts", """
                {"holdId":"%s","idempotencyKey":"%s","simulateSuccess":true%s}
                """.formatted(holdId, key, extraJson));
    }

    private String lineIdOf(String holdId) {
        return jdbc.queryForObject("SELECT id FROM hold_line WHERE hold_id = ?", String.class, holdId);
    }

    private BigDecimal storedPaymentAmount(String holdId) {
        return jdbc.queryForObject("SELECT amount FROM payment_attempt WHERE hold_id = ?", BigDecimal.class, holdId);
    }

    @Test
    void clientSuppliedAmountIsIgnored_paymentIsTakenForServerComputedTotal() {
        String holdId = seedHold(REAL_PRICE, true);

        ResponseEntity<String> response = pay(holdId, "k-" + holdId, ",\"amount\":1.00");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(storedPaymentAmount(holdId)).isEqualByComparingTo(REAL_PRICE);
    }

    @Test
    void clientSuppliedLinePricesAreIgnored_reservationLocksServerPrice() {
        String holdId = seedHold(REAL_PRICE, true);
        assertThat(pay(holdId, "k-" + holdId, "").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> confirm = post("/api/v1/reservations/confirm", """
                {"holdId":"%s","linePrices":[{"holdLineId":"%s","price":0.01}]}
                """.formatted(holdId, lineIdOf(holdId)));

        assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        BigDecimal locked = jdbc.queryForObject("""
                SELECT rl.locked_price FROM reservation_line rl
                JOIN reservation r ON r.id = rl.reservation_id WHERE r.hold_id = ?
                """, BigDecimal.class, holdId);
        assertThat(locked).isEqualByComparingTo(REAL_PRICE);
    }

    @Test
    void confirmIsRejected_whenPaidAmountDiffersFromServerTotal() {
        String holdId = seedHold(REAL_PRICE, true);
        // A SUCCESS attempt for the wrong amount (e.g. created before a price change).
        jdbc.update("""
                INSERT INTO payment_attempt (id, hold_id, idempotency_key, status, amount, created_at, version)
                VALUES (?, ?, ?, 'SUCCESS', 1.00, NOW(), 0)
                """, UUID.randomUUID().toString(), holdId, "underpaid-" + holdId);

        ResponseEntity<String> confirm = post("/api/v1/reservations/confirm", "{\"holdId\":\"" + holdId + "\"}");

        assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservation WHERE hold_id = ?", Integer.class, holdId))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM hold WHERE id = ?", String.class, holdId))
                .isEqualTo("ACTIVE");
    }

    @Test
    void unpricedPool_cannotBePaidFor_failsClosed() {
        String holdId = seedHold(null, true); // pool has no TicketTier

        ResponseEntity<String> response = pay(holdId, "k-" + holdId, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt WHERE hold_id = ?", Integer.class, holdId))
                .isZero();
    }

    @Test
    void holdWithNoLines_cannotBePaidFor() {
        String holdId = seedHold(null, false);

        ResponseEntity<String> response = pay(holdId, "k-" + holdId, "");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void idempotencyKeyOfAnotherHoldsAttempt_isRejected_andNeverEchoed() {
        String holdA = seedHold(REAL_PRICE, true);
        String holdB = seedHold(REAL_PRICE, true);
        String sharedKey = "shared-" + UUID.randomUUID();
        assertThat(pay(holdA, sharedKey, "").getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> replay = pay(holdB, sharedKey, "");

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt WHERE hold_id = ?", Integer.class, holdB))
                .isZero();
    }

    @Test
    void sameKeyRetryOnSameHold_stillIdempotent() {
        String holdId = seedHold(REAL_PRICE, true);
        String key = "retry-" + holdId;

        ResponseEntity<String> first = pay(holdId, key, "");
        ResponseEntity<String> second = pay(holdId, key, "");

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt WHERE hold_id = ?", Integer.class, holdId))
                .isEqualTo(1);
    }
}
