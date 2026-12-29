package com.stranger.application.authentication.security;

import com.stranger.application.Application;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.nio.charset.StandardCharsets;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * Tests authentication rate limiting through StoreApp's actual HTTP API.
 *
 * Unlike service-level tests, these tests exercise:
 *
 * - Spring Security.
 * - CSRF protection.
 * - AuthController.
 * - AuthRateLimitService.
 * - Redis.
 * - GlobalExceptionHandler.
 *
 * PostgreSQL and Redis are real Testcontainers instances.
 */
@SpringBootTest(
        classes = Application.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@Testcontainers
class AuthenticationRateLimitHttpIntegrationTest {

    private static final String REDIS_NAMESPACE =
            "storeapp:session";

    private static final String RATE_LIMIT_KEY_PATTERN =
            "storeapp:auth-rate-limit:v1:*";

    private static final String TEST_PASSWORD =
            "Auth-Rate-Test-Password-123!";

    private static final String TEST_PROMETHEUS_USERNAME =
            "test-prometheus";

    private static final String TEST_PROMETHEUS_PASSWORD =
            "test-prometheus-password";

    private static final String TEST_NODE_TOKEN =
            "storeapp-test-node-token";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /*
     * This secret is used only by integration tests.
     *
     * It is deliberately independent of the developer's
     * real authentication rate-limit secret.
     */
    private static final String TEST_HMAC_SECRET =
            Base64.getEncoder().encodeToString(
                    "storeapp-auth-rate-limit-test-secret"
                            .getBytes(StandardCharsets.UTF_8)
            );

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_auth_rate_limit_test")
                    .withUsername("test")
                    .withPassword("test");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            )
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureInfrastructure(
            DynamicPropertyRegistry registry
    ) {

        // PostgreSQL configuration.
        registry.add(
                "spring.datasource.url",
                POSTGRES::getJdbcUrl
        );

        registry.add(
                "spring.datasource.username",
                POSTGRES::getUsername
        );

        registry.add(
                "spring.datasource.password",
                POSTGRES::getPassword
        );

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Redis configuration.
        registry.add(
                "spring.data.redis.host",
                REDIS::getHost
        );

        registry.add(
                "spring.data.redis.port",
                REDIS::getFirstMappedPort
        );

        registry.add(
                "spring.session.data.redis.namespace",
                () -> REDIS_NAMESPACE
        );

        // Required application security configuration.
        registry.add(
                "PROMETHEUS_USERNAME",
                () -> TEST_PROMETHEUS_USERNAME
        );

        registry.add(
                "PROMETHEUS_PASSWORD",
                () -> TEST_PROMETHEUS_PASSWORD
        );

        registry.add(
                "STOREAPP_NODE_TOKEN",
                () -> TEST_NODE_TOKEN
        );

        // Test-only HMAC secret.
        registry.add(
                "storeapp.auth.rate-limit.hmac-secret",
                () -> TEST_HMAC_SECRET
        );

        /*
         * Keep the IP-wide limits high.
         *
         * The IP + email limits are deliberately set to one request
         * so the HTTP tests can verify rejection with two requests.
         */
        registry.add(
                "storeapp.auth.rate-limit.login.ip.max-requests",
                () -> 100
        );

        registry.add(
                "storeapp.auth.rate-limit.login.ip.window",
                () -> "5m"
        );

        registry.add(
                "storeapp.auth.rate-limit.login.ip-email.max-requests",
                () -> 1
        );

        registry.add(
                "storeapp.auth.rate-limit.login.ip-email.window",
                () -> "15m"
        );

        registry.add(
                "storeapp.auth.rate-limit.registration.ip.max-requests",
                () -> 100
        );

        registry.add(
                "storeapp.auth.rate-limit.registration.ip.window",
                () -> "1h"
        );

        registry.add(
                "storeapp.auth.rate-limit.registration.ip-email.max-requests",
                () -> 2
        );

        registry.add(
                "storeapp.auth.rate-limit.registration.ip-email.window",
                () -> "1h"
        );

        // Isolated storage directories.
        registry.add(
                "storeapp.storage.root",
                () -> "target/auth-rate-limit-test/objects"
        );

        registry.add(
                "storeapp.storage.upload-root",
                () -> "target/auth-rate-limit-test/uploads"
        );
        // Deliberately small pool to expose nested-transaction starvation.
        registry.add(
                "spring.datasource.hikari.maximum-pool-size",
                () -> 4
        );

// Fail reasonably quickly if all connections become occupied.
        registry.add(
                "spring.datasource.hikari.connection-timeout",
                () -> 5000L
        );
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JsonMapper objectMapper;

    @MockitoSpyBean
    private StringRedisTemplate redisTemplate;


    // ============================================================
    // TEST SETUP
    // ============================================================

    @BeforeEach
    void clearAuthenticationRateLimitCounters() {

        /*
         * Tests share one Redis database.
         *
         * Remove only authentication rate-limit keys.
         * Do not flush the entire database because Spring Session
         * also uses this Redis instance.
         */
        Set<String> keys = redisTemplate.keys(
                RATE_LIMIT_KEY_PATTERN
        );

        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }


    // ============================================================
    // LOGIN RATE LIMITING
    // ============================================================

    @Test
    void shouldReturn429WhenLoginLimitIsExceeded()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String email = "missing-"
                + UUID.randomUUID()
                + "@example.test";

        Map<String, String> loginBody = Map.of(
                "email", email,
                "password", TEST_PASSWORD
        );

        // First request is allowed to reach authentication.
        HttpResponse<String> firstResponse = postJson(
                client,
                "/api/auth/login",
                loginBody
        );

        assertEquals(
                401,
                firstResponse.statusCode(),
                "The first invalid login should return 401. Response: "
                        + firstResponse.body()
        );

        // Second request exceeds the IP + email limit.
        HttpResponse<String> secondResponse = postJson(
                client,
                "/api/auth/login",
                loginBody
        );

        assertRateLimited(
                secondResponse,
                "/api/auth/login"
        );
    }


    // ============================================================
    // REGISTRATION RATE LIMITING
    // ============================================================

    @Test
    void shouldReturn429WhenRegistrationLimitIsExceeded()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String email = "registration-"
                + UUID.randomUUID()
                + "@example.test";

        Map<String, String> registrationBody = Map.of(
                "email", email,
                "password", TEST_PASSWORD
        );

        // The first registration should succeed.
        HttpResponse<String> firstResponse = postJson(
                client,
                "/api/auth/register",
                registrationBody
        );

        assertEquals(
                200,
                firstResponse.statusCode(),
                firstResponse.body()
        );

        // The second request receives the same generic response.
        HttpResponse<String> secondResponse = postJson(
                client,
                "/api/auth/register",
                registrationBody
        );

        assertEquals(
                firstResponse.body(),
                secondResponse.body(),
                "Duplicate registration must not reveal email existence."
        );

        // The third request exceeds the configured limit.
        HttpResponse<String> thirdResponse = postJson(
                client,
                "/api/auth/register",
                registrationBody
        );

        assertRateLimited(
                thirdResponse,
                "/api/auth/register"
        );
    }


    // ============================================================
    // ACCOUNT ENUMERATION PROTECTION
    // ============================================================

    @Test
    void shouldReturnSameResponseForExistingAndNewEmailAddresses()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String email = "enumeration-"
                + UUID.randomUUID()
                + "@example.test";

        HttpResponse<String> firstResponse = postJson(
                client,
                "/api/auth/register",
                Map.of(
                        "email", email,
                        "password", TEST_PASSWORD
                )
        );

        HttpResponse<String> duplicateResponse = postJson(
                client,
                "/api/auth/register",
                Map.of(
                        "email", email.toUpperCase(),
                        "password", TEST_PASSWORD
                )
        );

        assertEquals(
                200,
                firstResponse.statusCode()
        );

        assertEquals(
                200,
                duplicateResponse.statusCode()
        );

        assertEquals(
                firstResponse.body(),
                duplicateResponse.body(),
                "Existing and new emails must receive identical responses."
        );
    }


    // ============================================================
    // INDEPENDENT EMAIL COUNTERS
    // ============================================================

    @Test
    void shouldAllowSeparateLoginAttemptsForDifferentEmails()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String firstEmail = "first-"
                + UUID.randomUUID()
                + "@example.test";

        String secondEmail = "second-"
                + UUID.randomUUID()
                + "@example.test";

        HttpResponse<String> firstResponse = postJson(
                client,
                "/api/auth/login",
                Map.of(
                        "email", firstEmail,
                        "password", TEST_PASSWORD
                )
        );

        HttpResponse<String> secondResponse = postJson(
                client,
                "/api/auth/login",
                Map.of(
                        "email", secondEmail,
                        "password", TEST_PASSWORD
                )
        );

        /*
         * Both requests should reach authentication.
         *
         * The IP-wide limit is 100, and each email has its
         * own IP + email counter.
         */
        assertEquals(
                401,
                firstResponse.statusCode(),
                firstResponse.body()
        );

        assertEquals(
                401,
                secondResponse.statusCode(),
                secondResponse.body()
        );
    }


    // ============================================================
    // CSRF PROTECTION
    // ============================================================

    @Test
    void shouldKeepCsrfProtectionEnabled()
            throws Exception {

        HttpClient client = HttpClient.newHttpClient();

        URI baseUri = URI.create(
                "http://localhost:" + port
        );

        String email = "csrf-"
                + UUID.randomUUID()
                + "@example.test";

        String body = objectMapper.writeValueAsString(
                Map.of(
                        "email", email,
                        "password", TEST_PASSWORD
                )
        );

        // Deliberately do not send a CSRF token.
        HttpRequest request = HttpRequest.newBuilder(
                        baseUri.resolve("/api/auth/register")
                )
                .header("Content-Type", "application/json")
                .POST(
                        HttpRequest.BodyPublishers.ofString(body)
                )
                .build();

        HttpResponse<String> response = client.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(
                403,
                response.statusCode(),
                "Registration must still require a valid CSRF token."
        );
    }

    // ============================================================
// CONCURRENT REGISTRATION
// ============================================================

    @Test
    void shouldHandleConcurrentRegistrationsWithSmallConnectionPool()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String emailPrefix = "pool-pressure-"
                + UUID.randomUUID();

        int registrationCount = 8;

        List<String> emails = new ArrayList<>();

        List<CompletableFuture<HttpResponse<String>>> futures =
                new ArrayList<>();

        /*
         * Use different email addresses so the per-email rate limit
         * does not interfere with the concurrency test.
         */

        for (int index = 0; index < registrationCount; index++) {

            String email = emailPrefix + "-"
                    + index
                    + "@example.test";

            emails.add(email);

            String jsonBody = objectMapper.writeValueAsString(
                    Map.of(
                            "email", email,
                            "password", TEST_PASSWORD
                    )
            );

            HttpRequest request = HttpRequest.newBuilder(
                            client.baseUri().resolve("/api/auth/register")
                    )
                    .header("Content-Type", "application/json")
                    .header(
                            client.csrfHeaderName(),
                            client.csrfToken()
                    )
                    .POST(
                            HttpRequest.BodyPublishers.ofString(jsonBody)
                    )
                    .build();

            futures.add(
                    client.httpClient().sendAsync(
                            request,
                            HttpResponse.BodyHandlers.ofString()
                    )
            );
        }

        // Wait for every concurrent registration to finish.
        for (CompletableFuture<HttpResponse<String>> future : futures) {

            HttpResponse<String> response =
                    future.get(30, TimeUnit.SECONDS);

            assertEquals(
                    200,
                    response.statusCode(),
                    "Registration failed: " + response.body()
            );
        }

        // Verify that PostgreSQL contains all eight accounts.
        Integer userCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM users
                WHERE email LIKE ?
                """,
                Integer.class,
                emailPrefix + "-%@example.test"
        );

        assertEquals(
                registrationCount,
                userCount,
                "Every concurrent registration should create one account."
        );
    }

    @Test
    void shouldHandleConcurrentRegistrationForSameEmail()
            throws Exception {

        TestHttpClient client = createHttpClient();

        String email = "concurrent-registration-"
                + UUID.randomUUID()
                + "@example.test";

        String jsonBody = objectMapper.writeValueAsString(
                Map.of(
                        "email", email,
                        "password", TEST_PASSWORD
                )
        );

        /*
         * Both requests use the same email, HTTP client,
         * CSRF token, and session.
         *
         * The registration IP/email limit is configured to allow
         * exactly two requests in this integration test.
         */

        HttpRequest firstRequest = HttpRequest.newBuilder(
                        client.baseUri().resolve("/api/auth/register")
                )
                .header("Content-Type", "application/json")
                .header(
                        client.csrfHeaderName(),
                        client.csrfToken()
                )
                .POST(
                        HttpRequest.BodyPublishers.ofString(jsonBody)
                )
                .build();

        HttpRequest secondRequest = HttpRequest.newBuilder(
                        client.baseUri().resolve("/api/auth/register")
                )
                .header("Content-Type", "application/json")
                .header(
                        client.csrfHeaderName(),
                        client.csrfToken()
                )
                .POST(
                        HttpRequest.BodyPublishers.ofString(jsonBody)
                )
                .build();

        // Submit both requests without waiting for either response.
        CompletableFuture<HttpResponse<String>> firstFuture =
                client.httpClient().sendAsync(
                        firstRequest,
                        HttpResponse.BodyHandlers.ofString()
                );

        CompletableFuture<HttpResponse<String>> secondFuture =
                client.httpClient().sendAsync(
                        secondRequest,
                        HttpResponse.BodyHandlers.ofString()
                );

        HttpResponse<String> firstResponse =
                firstFuture.get(30, TimeUnit.SECONDS);

        HttpResponse<String> secondResponse =
                secondFuture.get(30, TimeUnit.SECONDS);

        // Neither request should produce a database error.
        assertEquals(
                200,
                firstResponse.statusCode(),
                firstResponse.body()
        );

        assertEquals(
                200,
                secondResponse.statusCode(),
                secondResponse.body()
        );

        // Both responses must be indistinguishable.
        assertEquals(
                firstResponse.body(),
                secondResponse.body()
        );

        // PostgreSQL must contain exactly one account for this email.
        Integer userCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM users
                WHERE LOWER(email) = LOWER(?)
                """,
                Integer.class,
                email
        );

        assertEquals(
                1,
                userCount,
                "Concurrent registration must create exactly one user."
        );
    }



// ============================================================
// REDIS FAILURE HTTP RESPONSE
// ============================================================

@Test
void shouldReturn503WhenRedisIsUnavailable()
        throws Exception {

    TestHttpClient client = createHttpClient();

    /*
     * Simulate a Redis connection failure during authentication
     * rate-limit evaluation.
     *
     * The real Redis-backed HTTP session remains available.
     */
    doThrow(
            new RedisConnectionFailureException(
                    "Simulated Redis connection failure"
            )
    ).when(redisTemplate).execute(
            any(RedisScript.class),
            anyList(),
            any(Object[].class)
    );

    try {

        // ----------------------------------------------------
        // LOGIN
        // ----------------------------------------------------

        HttpResponse<String> loginResponse = postJson(
                client,
                "/api/auth/login",
                Map.of(
                        "email",
                        "redis-outage@example.test",
                        "password",
                        TEST_PASSWORD
                )
        );

        assertServiceUnavailable(
                loginResponse,
                "/api/auth/login"
        );


        // ----------------------------------------------------
        // REGISTRATION
        // ----------------------------------------------------

        HttpResponse<String> registrationResponse = postJson(
                client,
                "/api/auth/register",
                Map.of(
                        "email",
                        "redis-outage-register@example.test",
                        "password",
                        TEST_PASSWORD
                )
        );

        assertServiceUnavailable(
                registrationResponse,
                "/api/auth/register"
        );

    } finally {

        // Restore the real Redis template behavior.
        reset(redisTemplate);
    }
}


/**
 * Verifies StoreApp's standard HTTP 503 response.
 */
private void assertServiceUnavailable(
        HttpResponse<String> response,
        String expectedPath
) throws Exception {

    assertEquals(
            503,
            response.statusCode(),
            "Expected HTTP 503. Response: " + response.body()
    );

    JsonNode error = objectMapper.readTree(
            response.body()
    );

    assertEquals(
            503,
            error.path("status").asInt()
    );

    assertEquals(
            "Service Unavailable",
            error.path("error").asText()
    );

    assertEquals(
            "Authentication is temporarily unavailable",
            error.path("message").asText()
    );

    assertEquals(
            expectedPath,
            error.path("path").asText()
    );
}
    // ============================================================
    // HTTP CLIENT AND CSRF HELPERS
    // ============================================================

    /**
     * Creates an HTTP client and obtains a real CSRF token.
     *
     * The CookieManager preserves the session cookie created
     * by the CSRF endpoint.
     */
    private TestHttpClient createHttpClient()
            throws Exception {

        CookieManager cookieManager = new CookieManager();

        cookieManager.setCookiePolicy(
                CookiePolicy.ACCEPT_ALL
        );

        HttpClient httpClient = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .build();

        URI baseUri = URI.create(
                "http://localhost:" + port
        );

        HttpRequest csrfRequest = HttpRequest.newBuilder(
                        baseUri.resolve("/api/auth/csrf")
                )
                .GET()
                .build();

        HttpResponse<String> csrfResponse = httpClient.send(
                csrfRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(
                200,
                csrfResponse.statusCode(),
                "CSRF endpoint should be accessible."
        );

        JsonNode csrfJson = objectMapper.readTree(
                csrfResponse.body()
        );

        String csrfToken = csrfJson.path("token").asText();

        String csrfHeaderName =
                csrfJson.path("headerName").asText();

        assertFalse(
                csrfToken.isBlank(),
                "CSRF token must not be blank."
        );

        assertFalse(
                csrfHeaderName.isBlank(),
                "CSRF header name must not be blank."
        );

        return new TestHttpClient(
                httpClient,
                baseUri,
                csrfToken,
                csrfHeaderName
        );
    }

    /**
     * Sends a JSON POST request with the CSRF token and session cookie.
     */
    private HttpResponse<String> postJson(
            TestHttpClient client,
            String path,
            Map<String, String> body
    ) throws Exception {

        String json = objectMapper.writeValueAsString(body);

        HttpRequest request = HttpRequest.newBuilder(
                        client.baseUri().resolve(path)
                )
                .header("Content-Type", "application/json")
                .header(
                        client.csrfHeaderName(),
                        client.csrfToken()
                )
                .POST(
                        HttpRequest.BodyPublishers.ofString(json)
                )
                .build();

        return client.httpClient().send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );
    }


    // ============================================================
    // RATE-LIMIT RESPONSE ASSERTIONS
    // ============================================================

    /**
     * Verifies the complete HTTP 429 response.
     *
     * This checks both the Retry-After header and StoreApp's
     * standard ApiErrorResponse JSON structure.
     */
    private void assertRateLimited(
            HttpResponse<String> response,
            String expectedPath
    ) throws Exception {

        assertEquals(
                429,
                response.statusCode(),
                "Expected HTTP 429. Response: " + response.body()
        );

        String retryAfter = response.headers()
                .firstValue("Retry-After")
                .orElseThrow(() ->
                        new AssertionError(
                                "Retry-After header is missing."
                        )
                );

        long retryAfterSeconds = Long.parseLong(retryAfter);

        assertTrue(
                retryAfterSeconds >= 1,
                "Retry-After must contain a positive number of seconds."
        );

        JsonNode error = objectMapper.readTree(
                response.body()
        );

        assertEquals(
                429,
                error.path("status").asInt()
        );

        assertEquals(
                "Too Many Requests",
                error.path("error").asText()
        );

        assertEquals(
                expectedPath,
                error.path("path").asText()
        );

        assertFalse(
                error.path("message").asText().isBlank()
        );
    }


    // ============================================================
    // TEST CLIENT DATA
    // ============================================================

    private record TestHttpClient(
            HttpClient httpClient,
            URI baseUri,
            String csrfToken,
            String csrfHeaderName
    ) {
    }
}