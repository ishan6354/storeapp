package com.stranger.application.authentication.service;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.mock.web.MockHttpServletRequest;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests authentication rate limiting against a real Redis server.
 *
 * This verifies that:
 *
 * 1. IP-based limits work.
 * 2. IP and email combination limits work.
 * 3. Registration and login use independent counters.
 * 4. Separate service instances share Redis counters.
 * 5. Concurrent requests cannot bypass the configured limits.
 * 6. Expired counters allow requests again.
 * 7. Email addresses are not stored directly in Redis keys.
 */
@Testcontainers
class AuthRateLimitServiceRedisIntegrationTest {

    private static final String REDIS_KEY_PATTERN =
            "storeapp:auth-rate-limit:v1:*";

    /*
     * Test-only HMAC key.
     *
     * Production uses STOREAPP_AUTH_RATE_LIMIT_HMAC_SECRET.
     */
    private static final String TEST_HMAC_SECRET =
            Base64.getEncoder().encodeToString(new byte[32]);

    private static final DefaultRedisScript<Long> REDIS_TIME_SCRIPT =
            new DefaultRedisScript<>(
                    """
                    local t = redis.call('TIME')
                    return tonumber(t[1]) * 1000
                        + math.floor(tonumber(t[2]) / 1000)
                    """,
                    Long.class
            );

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            )
                    .withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {

        RedisStandaloneConfiguration configuration =
                new RedisStandaloneConfiguration(
                        REDIS.getHost(),
                        REDIS.getFirstMappedPort()
                );

        connectionFactory =
                new LettuceConnectionFactory(configuration);

        connectionFactory.afterPropertiesSet();
        connectionFactory.start();

        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();

        // Each test starts with an empty Redis database.
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    @AfterEach
    void tearDown() {

        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    /**
     * Creates a rate limiter with configurable policies.
     */
    private AuthRateLimitService createService(
            int loginIpLimit,
            Duration loginIpWindow,
            int loginIpEmailLimit,
            Duration loginIpEmailWindow,
            int registrationIpLimit,
            Duration registrationIpWindow,
            int registrationIpEmailLimit,
            Duration registrationIpEmailWindow
    ) {

        return new AuthRateLimitService(
                redisTemplate,
                TEST_HMAC_SECRET,

                loginIpLimit,
                loginIpWindow,

                loginIpEmailLimit,
                loginIpEmailWindow,

                registrationIpLimit,
                registrationIpWindow,

                registrationIpEmailLimit,
                registrationIpEmailWindow
        );
    }

    /**
     * Creates a test HTTP request with a specific client IP.
     */
    private HttpServletRequest request(String ip) {

        MockHttpServletRequest request =
                new MockHttpServletRequest();

        request.setRemoteAddr(ip);

        return request;
    }

    // ============================================================
    // IP-BASED LOGIN LIMIT
    // ============================================================

    @Test
    void shouldEnforceLoginIpLimit() {

        AuthRateLimitService service = createService(
                2,
                Duration.ofMinutes(5),

                100,
                Duration.ofMinutes(15),

                10,
                Duration.ofHours(1),

                3,
                Duration.ofHours(1)
        );

        HttpServletRequest request =
                request("203.0.113.10");

        assertEquals(
                0,
                service.checkLogin(request, "first@example.com")
        );

        assertEquals(
                0,
                service.checkLogin(request, "second@example.com")
        );

        long retryAfter = service.checkLogin(
                request,
                "third@example.com"
        );

        assertTrue(
                retryAfter > 0,
                "The third login request must be rejected."
        );
    }

    // ============================================================
    // IP + EMAIL LOGIN LIMIT
    // ============================================================

    @Test
    void shouldNotResetLimitAtFixedWindowBoundary()
            throws InterruptedException {

        long windowMillis = 10_000;

        AuthRateLimitService service = createService(
                2,
                Duration.ofMillis(windowMillis),

                100,
                Duration.ofSeconds(30),

                10,
                Duration.ofHours(1),

                100,
                Duration.ofHours(1)
        );

        HttpServletRequest request =
                request("203.0.113.80");

        /*
         * Wait until approximately 4–6 seconds before the next
         * fixed-window boundary according to Redis server time.
         */
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(15);

        while (true) {

            long now = redisTimeMillis();

            long remaining =
                    windowMillis - (now % windowMillis);

            if (remaining >= 4_000 && remaining <= 6_000) {
                break;
            }

            assertTrue(
                    System.nanoTime() < deadline,
                    "Could not reach the required Redis time window."
            );

            Thread.sleep(25);
        }

        long originalWindowId =
                redisTimeMillis() / windowMillis;

        // Fill the IP limit immediately before the boundary.
        assertEquals(
                0,
                service.checkLogin(request, "first@example.com")
        );

        assertEquals(
                0,
                service.checkLogin(request, "second@example.com")
        );

        assertEquals(
                originalWindowId,
                redisTimeMillis() / windowMillis,
                "Initial requests must occur before the boundary."
        );

        // Wait until Redis confirms that the boundary has passed.
        while (redisTimeMillis() / windowMillis == originalWindowId) {

            assertTrue(
                    System.nanoTime() < deadline,
                    "Timed out waiting for the Redis window boundary."
            );

            Thread.sleep(10);
        }

        /*
         * A fixed-window implementation would allow this request
         * because its counter would have reset.
         *
         * A sliding-window implementation must reject it because
         * the two previous requests are still within ten seconds.
         */
        assertTrue(
                service.checkLogin(
                        request,
                        "third@example.com"
                ) > 0,
                "Crossing a window boundary must not reset the sliding-window limit."
        );
    }

    @Test
    void shouldEnforceLoginIpEmailLimitIndependently() {

        AuthRateLimitService service = createService(
                3,
                Duration.ofMinutes(5),

                2,
                Duration.ofMinutes(15),

                10,
                Duration.ofHours(1),

                3,
                Duration.ofHours(1)
        );

        HttpServletRequest request =
                request("203.0.113.20");

        String email = "user@example.com";

        assertEquals(
                0,
                service.checkLogin(request, email)
        );

        assertEquals(
                0,
                service.checkLogin(request, email)
        );

        assertTrue(
                service.checkLogin(request, email) > 0,
                "The third attempt for the same IP and email must be rejected."
        );

        /*
         * The rejected request must not consume the IP-only counter.
         *
         * The IP limit is three, and only the first two requests
         * should have incremented that counter.
         */
        assertEquals(
                0,
                service.checkLogin(
                        request,
                        "another@example.com"
                )
        );
    }

    // ============================================================
    // LOGIN AND REGISTRATION COUNTERS
    // ============================================================

    @Test
    void shouldKeepRegistrationAndLoginCountersIndependent() {

        AuthRateLimitService service = createService(
                10,
                Duration.ofMinutes(5),

                10,
                Duration.ofMinutes(15),

                1,
                Duration.ofHours(1),

                10,
                Duration.ofHours(1)
        );

        HttpServletRequest request =
                request("203.0.113.30");

        assertEquals(
                0,
                service.checkRegistration(
                        request,
                        "first@example.com"
                )
        );

        assertTrue(
                service.checkRegistration(
                        request,
                        "second@example.com"
                ) > 0
        );

        // Registration requests must not consume login capacity.
        assertEquals(
                0,
                service.checkLogin(
                        request,
                        "first@example.com"
                )
        );
    }

    // ============================================================
    // SHARED REDIS STATE BETWEEN SERVICE INSTANCES
    // ============================================================

    @Test
    void shouldShareCountersBetweenIndependentServiceInstances() {

        AuthRateLimitService firstCoordinator =
                createService(
                        2,
                        Duration.ofMinutes(5),

                        100,
                        Duration.ofMinutes(15),

                        10,
                        Duration.ofHours(1),

                        3,
                        Duration.ofHours(1)
                );

        AuthRateLimitService secondCoordinator =
                createService(
                        2,
                        Duration.ofMinutes(5),

                        100,
                        Duration.ofMinutes(15),

                        10,
                        Duration.ofHours(1),

                        3,
                        Duration.ofHours(1)
                );

        HttpServletRequest request =
                request("203.0.113.40");

        assertEquals(
                0,
                firstCoordinator.checkLogin(
                        request,
                        "user1@example.com"
                )
        );

        assertEquals(
                0,
                secondCoordinator.checkLogin(
                        request,
                        "user2@example.com"
                )
        );

        assertTrue(
                firstCoordinator.checkLogin(
                        request,
                        "user3@example.com"
                ) > 0,
                "Both service instances must observe the same Redis counter."
        );
    }

    // ============================================================
    // CONCURRENT LOGIN REQUESTS
    // ============================================================

    @Test
    void shouldEnforceIpLimitUnderConcurrentRequests()
            throws Exception {

        int requestCount = 20;
        int allowedLimit = 5;

        AuthRateLimitService service = createService(
                allowedLimit,
                Duration.ofMinutes(5),

                100,
                Duration.ofMinutes(15),

                10,
                Duration.ofHours(1),

                3,
                Duration.ofHours(1)
        );

        ExecutorService executor =
                Executors.newFixedThreadPool(requestCount);

        CountDownLatch start =
                new CountDownLatch(1);

        List<Future<Long>> futures = new ArrayList<>();

        try {

            for (int i = 0; i < requestCount; i++) {

                final int requestNumber = i;

                Future<Long> future = executor.submit(() -> {

                    start.await();

                    return service.checkLogin(
                            request("203.0.113.50"),
                            "user" + requestNumber + "@example.com"
                    );
                });

                futures.add(future);
            }

            // Release all requests together.
            start.countDown();

            int allowed = 0;
            int rejected = 0;

            for (Future<Long> future : futures) {

                long retryAfter = future.get(
                        15,
                        TimeUnit.SECONDS
                );

                if (retryAfter == 0) {
                    allowed++;
                } else {
                    rejected++;
                }
            }

            assertEquals(
                    allowedLimit,
                    allowed,
                    "Exactly five requests must be accepted."
            );

            assertEquals(
                    requestCount - allowedLimit,
                    rejected,
                    "All remaining requests must be rejected."
            );

        } finally {

            start.countDown();

            executor.shutdownNow();
        }
    }

    // ============================================================
    // COUNTER EXPIRATION
    // ============================================================

    @Test
    void shouldAllowRequestsAfterWindowExpires()
            throws InterruptedException {

        AuthRateLimitService service = createService(
                1,
                Duration.ofMillis(300),

                10,
                Duration.ofMillis(300),

                10,
                Duration.ofMillis(300),

                10,
                Duration.ofMillis(300)
        );

        HttpServletRequest request =
                request("203.0.113.60");

        assertEquals(
                0,
                service.checkLogin(
                        request,
                        "user@example.com"
                )
        );

        assertTrue(
                service.checkLogin(
                        request,
                        "another@example.com"
                ) > 0
        );

        // Wait until the original fixed window has expired.
        Thread.sleep(1200);

        assertEquals(
                0,
                service.checkLogin(
                        request,
                        "third@example.com"
                ),
                "A request should be allowed after the window expires."
        );
    }

    // ============================================================
    // EMAIL PRIVACY
    // ============================================================

    @Test
    void shouldNotStoreRawEmailAddressesInRedisKeys() {

        AuthRateLimitService service = createService(
                10,
                Duration.ofMinutes(5),

                10,
                Duration.ofMinutes(15),

                10,
                Duration.ofHours(1),

                3,
                Duration.ofHours(1)
        );

        String email = "private-user@example.com";

        assertEquals(
                0,
                service.checkLogin(
                        request("203.0.113.70"),
                        email
                )
        );

        Set<String> keys = redisTemplate.keys(
                REDIS_KEY_PATTERN
        );

        assertNotNull(keys);
        assertFalse(keys.isEmpty());

        assertTrue(
                keys.stream().noneMatch(key -> key.contains(email)),
                "Redis keys must not expose raw email addresses."
        );
    }
    private long redisTimeMillis() {

        Long time = redisTemplate.execute(
                REDIS_TIME_SCRIPT,
                List.of()
        );

        assertNotNull(time, "Redis did not return its server time.");

        return time;
    }
}