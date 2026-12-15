package com.reserv_engine;

import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.MySQLContainer;

/**
 * Base class for every concurrency/integration test in this project.
 *
 * Spins up a REAL MySQL 9.4.0 container — the exact same version your dev
 * Docker setup runs (docker exec ... mysql --version confirmed 9.4.0) — not
 * H2 or any in-memory substitute. This matters concretely for this project:
 * every real bug found so far (the insert-before-update flush-order
 * deadlock, the findByIdForUpdate identity-map staleness, the REPEATABLE
 * READ idempotency-recovery snapshot bug, the chk_pool_capacity_bounds
 * constraint violation) was a genuine InnoDB/MySQL behavior that an
 * in-memory database would not reproduce. A test suite that passes against
 * the wrong engine would be worse than no test suite — it would report
 * false confidence.
 *
 * @ServiceConnection auto-configures Spring's DataSource (url/username/
 * password) to point at this container — no manual @DynamicPropertySource
 * wiring needed. Flyway then runs your real migrations against it on
 * startup, same as it does against your real dev DB, so the schema itself
 * is under test too, not just the Java code.
 *
 * webEnvironment = RANDOM_PORT starts a real embedded server (not
 * MockMvc's fake dispatcher) — this matters for concurrency tests
 * specifically, since we need genuine concurrent HTTP requests hitting a
 * real socket, not calls funneled through a single shared test transaction.
 */
@ExtendWith(org.springframework.test.context.junit.jupiter.SpringExtension.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "spring.docker.compose.enabled=false")
@AutoConfigureTestRestTemplate
public abstract class AbstractIntegrationTest {

    // Singleton container: started once per JVM and shared by every test class.
    // Do NOT use @Testcontainers/@Container here: that stops the container after
    // each test class, while Spring's context cache keeps reusing the old
    // ApplicationContext whose DataSource still points at the dead container's
    // port -> "Communications link failure" / "Connection refused" from the
    // second test class onward. Testcontainers' Ryuk cleans the container up
    // when the JVM exits.
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:9.4.0");

    static {
        mysql.start();
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        // jwt.secret has no default in application.properties (it comes from the
        // JWT_SECRET env var in real environments). Tests use their own fixed,
        // non-secret value.
        registry.add("jwt.secret", () -> "test-only-jwt-secret-not-used-anywhere-else-0123456789");
        registry.add("razorpay.key-id", () -> "rzp_test_dummykeyid");
        registry.add("razorpay.key-secret", () -> "dummy-key-secret-for-tests");
        registry.add("razorpay.webhook-secret", () -> "dummy-webhook-secret-for-tests");
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate tierSeedJdbc;

    /**
     * Gives a raw-SQL-seeded ResourcePool an authoritative server-side price
     * by attaching a real TicketTier (plus the minimal user/venue/hall/event/
     * showtime chain its foreign keys require). Needed because the Engine now
     * prices every Hold from TicketTier and refuses to sell an unpriced pool.
     */
    protected void seedTier(String poolId, BigDecimal unitPrice) {
        String windowId = tierSeedJdbc.queryForObject(
                "SELECT availability_window_id FROM resource_pool WHERE id = ?", String.class, poolId);
        String userId = UUID.randomUUID().toString();
        String venueId = UUID.randomUUID().toString();
        String hallId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        String showtimeId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();

        tierSeedJdbc.update("INSERT INTO users (id, email, password_hash, created_at, updated_at) VALUES (?, ?, 'x', ?, ?)",
                userId, "tier-seed-" + userId + "@example.com", now, now);
        tierSeedJdbc.update("INSERT INTO venues (id, manager_id, name) VALUES (?, ?, 'seed venue')", venueId, userId);
        tierSeedJdbc.update("INSERT INTO halls (id, venue_id, name) VALUES (?, ?, 'seed hall')", hallId, venueId);
        tierSeedJdbc.update("INSERT INTO events (id, organizer_id, title, lifecycle_status) VALUES (?, ?, 'seed event', 'PUBLISHED')",
                eventId, userId);
        tierSeedJdbc.update("INSERT INTO showtimes (id, event_id, hall_id, availability_window_id, start_time, end_time) VALUES (?, ?, ?, ?, ?, ?)",
                showtimeId, eventId, hallId, windowId, now.plusDays(1), now.plusDays(1).plusHours(2));
        tierSeedJdbc.update("INSERT INTO ticket_tiers (id, showtime_id, resource_pool_id, name, price) VALUES (?, ?, ?, 'seed tier', ?)",
                UUID.randomUUID().toString(), showtimeId, poolId, unitPrice);
    }

    protected String seedHold(String holderId, BigDecimal priceOrNull, boolean expired) {
        String windowId = UUID.randomUUID().toString();
        String poolId = UUID.randomUUID().toString();
        String holdId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime createdAt = expired ? now.minusHours(2) : now;
        LocalDateTime expiresAt = expired ? now.minusHours(1) : now.plusHours(1);

        tierSeedJdbc.update("""
            INSERT INTO availability_window (id, owner_id, start_time, end_time, created_at)
            VALUES (?, 'test-owner', NOW(), NOW() + INTERVAL 1 DAY, NOW())
            """, windowId);
        tierSeedJdbc.update("""
            INSERT INTO resource_pool
                (id, availability_window_id, owner_id, pool_mode, total_capacity, remaining_capacity, version, created_at)
            VALUES (?, ?, 'test-owner', 'COUNTER_BASED', 10, 9, 0, NOW())
            """, poolId, windowId);
        tierSeedJdbc.update("""
            INSERT INTO hold (id, holder_id, status, idempotency_key, created_at, expires_at, version)
            VALUES (?, ?, 'ACTIVE', ?, ?, ?, 0)
            """, holdId, holderId, "seed-hold-" + holdId, createdAt, expiresAt);
        tierSeedJdbc.update("""
            INSERT INTO hold_line (id, hold_id, resource_pool_id, resource_unit_id, quantity)
            VALUES (?, ?, ?, NULL, 1)
            """, UUID.randomUUID().toString(), holdId, poolId);
        if (priceOrNull != null) {
            seedTier(poolId, priceOrNull);
        }
        return holdId;
    }



    protected String baseUrl() {
        return "http://localhost:" + port;
    }
    private String extractSessionCookie(ResponseEntity<String> response) {
        String setCookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        if (setCookie == null) {
            throw new IllegalStateException("Login response had no Set-Cookie header");
        }
        // Set-Cookie carries attributes (Path, HttpOnly, SameSite...) that must
        // NOT be replayed in a request's Cookie header — only "name=value".
        return setCookie.split(";", 2)[0];
    }

    protected String signupAndLogin(String email, String password) {
        String signupBody = """
            {"email":"%s","password":"%s"}
            """.formatted(email, password);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        restTemplate.postForEntity(baseUrl() + "/auth/signup", new HttpEntity<>(signupBody, headers), String.class);

        ResponseEntity<String> loginResponse = restTemplate.postForEntity(
                baseUrl() + "/auth/login", new HttpEntity<>(signupBody, headers), String.class);

        // token is the first field in LoginResponse — cheap extraction, no need
        // to pull in the DTO class here and create a test->main dependency
        return extractSessionCookie(loginResponse);

    }

    protected String login(String email, String password) {
        String body = """
            {"email":"%s","password":"%s"}
            """.formatted(email, password);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = restTemplate.postForEntity(
                baseUrl() + "/auth/login", new HttpEntity<>(body, headers), String.class);
        return extractSessionCookie(response);
    }

    protected String currentUserId(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, token);
        ResponseEntity<String> meResponse = restTemplate.exchange(
                baseUrl() + "/users/me", org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        String body = meResponse.getBody();
        int start = body.indexOf("\"id\":\"") + 6;
        int end = body.indexOf("\"", start);
        return body.substring(start, end);
    }

    protected String grantOrganizerRole(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add(HttpHeaders.COOKIE, token);
        restTemplate.postForEntity(baseUrl() + "/users/me/roles",
                new HttpEntity<>("{\"role\":\"ORGANIZER\"}", headers), String.class);
        // caller must re-login after this to get a token with the updated roles claim
        return token;
    }
}