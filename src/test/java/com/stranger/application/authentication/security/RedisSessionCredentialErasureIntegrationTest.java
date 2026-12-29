package com.stranger.application.authentication.security;

import com.stranger.application.Application;
import com.stranger.application.authentication.domain.User;
import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.repository.UserRepository;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.crypto.password.PasswordEncoder;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.nio.charset.StandardCharsets;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Verifies that authenticated StoreApp users are saved in Redis
 * without retaining their password hashes.
 *
 * This test exercises the complete authentication and session flow:
 *
 * 1. Create a user in PostgreSQL.
 * 2. Request a CSRF token.
 * 3. Authenticate through the real login endpoint.
 * 4. Allow Spring Security to erase authentication credentials.
 * 5. Save the SecurityContext into the Redis-backed HTTP session.
 * 6. Read the serialized session directly from Redis.
 * 7. Deserialize the stored SecurityContext.
 * 8. Verify that credentials are absent while identity information remains.
 */
@SpringBootTest(
        classes = Application.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@Testcontainers
class RedisSessionCredentialErasureIntegrationTest {

    private static final String REDIS_NAMESPACE = "storeapp:session";

    private static final String SESSION_COOKIE_NAME = "STOREAPP_SESSION";

    private static final String TEST_PASSWORD =
            "StoreApp-Session-Test-Password-123!";

    private static final String TEST_PROMETHEUS_USERNAME =
            "test-prometheus";

    private static final String TEST_PROMETHEUS_PASSWORD =
            "test-prometheus-password";

    private static final String TEST_NODE_TOKEN =
            "storeapp-test-node-token";

    private static final String TEST_AUTH_RATE_LIMIT_HMAC_SECRET =
            Base64.getEncoder().encodeToString(
                    "storeapp-auth-rate-limit-test-secret"
                            .getBytes(StandardCharsets.UTF_8)
            );


    // ============================================================
    // TEST CONTAINERS
    // ============================================================

    /**
     * Real PostgreSQL database using StoreApp's Liquibase migrations.
     */
    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_session_test")
                    .withUsername("test")
                    .withPassword("test");


    /**
     * Real Redis server used by Spring Session.
     */
    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            )
                    .withExposedPorts(6379);


    // ============================================================
    // DYNAMIC SPRING CONFIGURATION
    // ============================================================

    @DynamicPropertySource
    static void configureInfrastructure(
            DynamicPropertyRegistry registry
    ) {

        // PostgreSQL connection.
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

        // Execute the application's actual Liquibase migrations.
        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Connect Spring Data Redis to the Redis container.
        registry.add(
                "spring.data.redis.host",
                REDIS::getHost
        );

        registry.add(
                "spring.data.redis.port",
                REDIS::getFirstMappedPort
        );

        /*
         * Match the property path used by application.yaml:
         *
         * spring:
         *   session:
         *     data:
         *       redis:
         *         namespace: storeapp:session
         */
        registry.add(
                "spring.session.data.redis.namespace",
                () -> REDIS_NAMESPACE
        );

        // Supply required Prometheus credentials.
        registry.add(
                "PROMETHEUS_USERNAME",
                () -> TEST_PROMETHEUS_USERNAME
        );

        registry.add(
                "PROMETHEUS_PASSWORD",
                () -> TEST_PROMETHEUS_PASSWORD
        );

        // Supply the storage-node authentication token.
        registry.add(
                "STOREAPP_NODE_TOKEN",
                () -> TEST_NODE_TOKEN
        );

        // Supply a test-only authentication rate-limit secret.
        registry.add(
                "storeapp.auth.rate-limit.hmac-secret",
                () -> TEST_AUTH_RATE_LIMIT_HMAC_SECRET
        );

        // Use isolated storage directories.
        registry.add(
                "storeapp.storage.root",
                () -> "target/redis-session-test/objects"
        );

        registry.add(
                "storeapp.storage.upload-root",
                () -> "target/redis-session-test/uploads"
        );
    }


    // ============================================================
    // AUTOWIRED COMPONENTS
    // ============================================================

    @LocalServerPort
    private int port;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JsonMapper objectMapper;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;


    // ============================================================
    // MAIN INTEGRATION TEST
    // ============================================================

    @Test
    void shouldNotStorePasswordHashInRedisAuthenticatedSession()
            throws Exception {

        // --------------------------------------------------------
        // STEP 1: CREATE A TEST USER IN POSTGRESQL
        // --------------------------------------------------------

        String email = "redis-session-"
                + UUID.randomUUID()
                + "@example.test";

        User user = new User(
                email,
                passwordEncoder.encode(TEST_PASSWORD)
        );

        User savedUser = userRepository.saveAndFlush(user);

        UUID expectedUserId = savedUser.getId();

        // Keep the actual database hash for later verification.
        String storedPasswordHash = savedUser.getPasswordHash();

        assertNotNull(storedPasswordHash);
        assertNotEquals(TEST_PASSWORD, storedPasswordHash);


        // --------------------------------------------------------
        // STEP 2: CREATE AN HTTP CLIENT WITH COOKIE SUPPORT
        // --------------------------------------------------------

        CookieManager cookieManager = new CookieManager();

        cookieManager.setCookiePolicy(CookiePolicy.ACCEPT_ALL);

        HttpClient httpClient = HttpClient.newBuilder()
                .cookieHandler(cookieManager)
                .build();

        URI baseUri = URI.create("http://localhost:" + port);


        // --------------------------------------------------------
        // STEP 3: REQUEST A CSRF TOKEN
        // --------------------------------------------------------

        HttpRequest csrfRequest = HttpRequest.newBuilder(
                        baseUri.resolve("/api/auth/csrf")
                )
                .GET()
                .build();

        HttpResponse<String> csrfResponse =
                httpClient.send(
                        csrfRequest,
                        HttpResponse.BodyHandlers.ofString()
                );

        assertEquals(
                200,
                csrfResponse.statusCode(),
                "CSRF endpoint should be accessible."
        );

        JsonNode csrfJson = objectMapper.readTree(csrfResponse.body());

        String csrfToken = csrfJson.path("token").asText();

        String csrfHeaderName = csrfJson.path("headerName").asText();

        assertFalse(csrfToken.isBlank());
        assertFalse(csrfHeaderName.isBlank());


        // --------------------------------------------------------
        // STEP 4: AUTHENTICATE THROUGH THE REAL LOGIN ENDPOINT
        // --------------------------------------------------------

        String loginBody = objectMapper.writeValueAsString(
                Map.of(
                        "email", email,
                        "password", TEST_PASSWORD
                )
        );

        HttpRequest loginRequest = HttpRequest.newBuilder(
                        baseUri.resolve("/api/auth/login")
                )
                .header("Content-Type", "application/json")
                .header(csrfHeaderName, csrfToken)
                .POST(
                        HttpRequest.BodyPublishers.ofString(loginBody)
                )
                .build();

        HttpResponse<String> loginResponse =
                httpClient.send(
                        loginRequest,
                        HttpResponse.BodyHandlers.ofString()
                );

        assertEquals(
                200,
                loginResponse.statusCode(),
                "Login should succeed with valid credentials. Response: "
                        + loginResponse.body()
        );


        // --------------------------------------------------------
        // STEP 5: VERIFY THE AUTHENTICATED SESSION
        // --------------------------------------------------------

        HttpRequest currentUserRequest = HttpRequest.newBuilder(
                        baseUri.resolve("/api/auth/me")
                )
                .GET()
                .build();

        HttpResponse<String> currentUserResponse =
                httpClient.send(
                        currentUserRequest,
                        HttpResponse.BodyHandlers.ofString()
                );

        assertEquals(
                200,
                currentUserResponse.statusCode(),
                "Authenticated session should remain valid."
        );

        JsonNode currentUserJson =
                objectMapper.readTree(currentUserResponse.body());

        assertEquals(
                expectedUserId.toString(),
                currentUserJson.path("userId").asText()
        );

        assertEquals(
                email,
                currentUserJson.path("email").asText()
        );


        // --------------------------------------------------------
        // STEP 6: EXTRACT THE SESSION COOKIE
        // --------------------------------------------------------

        HttpCookie sessionCookie = cookieManager.getCookieStore()
                .getCookies()
                .stream()
                .filter(cookie ->
                        SESSION_COOKIE_NAME.equals(cookie.getName())
                )
                .findFirst()
                .orElseThrow(() ->
                        new AssertionError(
                                "STOREAPP_SESSION cookie was not created."
                        )
                );

        String encodedSessionId = sessionCookie.getValue();

        assertFalse(encodedSessionId.isBlank());


        /*
         * Spring Session's default cookie serializer Base64-encodes
         * the session ID before placing it in the browser cookie.
         *
         * Redis uses the original session ID.
         */
        String sessionId;

        try {

            sessionId = new String(
                    Base64.getDecoder().decode(encodedSessionId),
                    StandardCharsets.UTF_8
            );

        } catch (IllegalArgumentException exception) {

            throw new AssertionError(
                    "The session cookie was not valid Base64.",
                    exception
            );
        }

        assertFalse(
                sessionId.isBlank(),
                "Decoded session ID must not be blank."
        );


        // --------------------------------------------------------
        // STEP 7: BUILD THE REDIS SESSION KEY
        // --------------------------------------------------------

        String redisKeyName =
                REDIS_NAMESPACE
                        + ":sessions:"
                        + sessionId;

        byte[] redisKey = redisKeyName.getBytes(
                StandardCharsets.UTF_8
        );


        // --------------------------------------------------------
        // STEP 8: READ THE ACTUAL SESSION FROM REDIS
        // --------------------------------------------------------

        Map<byte[], byte[]> sessionAttributes;

        try (RedisConnection connection =
                     redisConnectionFactory.getConnection()) {

            sessionAttributes =
                    connection.hashCommands().hGetAll(redisKey);
        }

        assertFalse(
                sessionAttributes.isEmpty(),
                "Authenticated session was not found in Redis. "
                        + "Redis key: " + redisKeyName
        );


        // --------------------------------------------------------
        // STEP 9: LOCATE THE SECURITY CONTEXT ATTRIBUTE
        // --------------------------------------------------------

        String securityContextAttribute =
                "sessionAttr:SPRING_SECURITY_CONTEXT";

        byte[] serializedSecurityContext = sessionAttributes
                .entrySet()
                .stream()
                .filter(entry ->
                        securityContextAttribute.equals(
                                new String(
                                        entry.getKey(),
                                        StandardCharsets.UTF_8
                                )
                        )
                )
                .map(Map.Entry::getValue)
                .findFirst()
                .orElseThrow(() ->
                        new AssertionError(
                                "SecurityContext was not found in Redis."
                        )
                );


        // --------------------------------------------------------
        // STEP 10: DESERIALIZE THE ACTUAL SECURITY CONTEXT
        // --------------------------------------------------------

        /*
         * Spring Session uses JDK serialization by default when
         * no custom springSessionDefaultRedisSerializer is defined.
         */
        JdkSerializationRedisSerializer serializer =
                new JdkSerializationRedisSerializer();

        Object deserializedObject =
                serializer.deserialize(serializedSecurityContext);

        assertNotNull(deserializedObject);

        assertInstanceOf(
                SecurityContext.class,
                deserializedObject
        );

        SecurityContext storedContext =
                (SecurityContext) deserializedObject;

        Authentication authentication =
                storedContext.getAuthentication();

        assertNotNull(authentication);

        assertInstanceOf(
                StoreAppUserPrincipal.class,
                authentication.getPrincipal()
        );

        StoreAppUserPrincipal storedPrincipal =
                (StoreAppUserPrincipal) authentication.getPrincipal();


        // --------------------------------------------------------
        // STEP 11: VERIFY USER IDENTITY SURVIVED SERIALIZATION
        // --------------------------------------------------------

        assertEquals(
                expectedUserId,
                storedPrincipal.userId()
        );

        assertEquals(
                email,
                storedPrincipal.email()
        );

        assertEquals(
                UserRole.USER,
                storedPrincipal.role()
        );

        assertTrue(storedPrincipal.isEnabled());

        assertTrue(
                authentication.getAuthorities()
                        .stream()
                        .anyMatch(authority ->
                                authority.getAuthority().equals("ROLE_USER")
                        )
        );


        // --------------------------------------------------------
        // STEP 12: VERIFY PASSWORD CREDENTIALS WERE ERASED
        // --------------------------------------------------------

        assertNull(
                storedPrincipal.passwordHash(),
                "Password hash must not survive session serialization."
        );

        assertNull(
                storedPrincipal.getPassword(),
                "Spring Security password accessor must return null."
        );

        assertNull(
                authentication.getCredentials(),
                "Authentication credentials must not be retained."
        );


        // --------------------------------------------------------
        // STEP 13: SEARCH ALL REDIS SESSION ATTRIBUTES
        // --------------------------------------------------------

        byte[] passwordHashBytes =
                storedPasswordHash.getBytes(StandardCharsets.UTF_8);

        byte[] rawPasswordBytes =
                TEST_PASSWORD.getBytes(StandardCharsets.UTF_8);

        for (Map.Entry<byte[], byte[]> entry :
                sessionAttributes.entrySet()) {

            byte[] attributeValue = entry.getValue();

            assertFalse(
                    containsBytes(attributeValue, passwordHashBytes),
                    "Password hash was found in Redis session attribute: "
                            + new String(
                            entry.getKey(),
                            StandardCharsets.UTF_8
                    )
            );

            assertFalse(
                    containsBytes(attributeValue, rawPasswordBytes),
                    "Raw password was found in Redis session data."
            );
        }

        // The serialized security context must retain the user's email.
        assertTrue(
                containsBytes(
                        serializedSecurityContext,
                        email.getBytes(StandardCharsets.UTF_8)
                ),
                "Authenticated email should survive serialization."
        );
    }


    // ============================================================
    // BYTE ARRAY SEARCH HELPER
    // ============================================================

    /**
     * Determines whether one byte array contains another byte array.
     *
     * This allows inspection of serialized binary Redis values
     * without converting the complete value into text.
     */
    private static boolean containsBytes(
            byte[] source,
            byte[] target
    ) {

        if (source == null || target == null) {
            return false;
        }

        if (target.length == 0 || target.length > source.length) {
            return false;
        }

        for (int start = 0;
             start <= source.length - target.length;
             start++) {

            boolean matches = true;

            for (int index = 0; index < target.length; index++) {

                if (source[start + index] != target[index]) {
                    matches = false;
                    break;
                }
            }

            if (matches) {
                return true;
            }
        }

        return false;
    }
}