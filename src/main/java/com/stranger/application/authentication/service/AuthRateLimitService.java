package com.stranger.application.authentication.service;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Provides distributed rate limiting for authentication endpoints.
 *
 * Redis is shared by all StoreApp coordinators, so every coordinator
 * observes the same authentication request counters.
 *
 * Email addresses and IP addresses are never stored directly in Redis.
 * We use HMAC-SHA256 fingerprints instead.
 */
@Service
public class AuthRateLimitService {

    private static final Logger log =
            LoggerFactory.getLogger(AuthRateLimitService.class);

    /*
     * All limiter keys share the same Redis Cluster hash tag.
     * This also allows the multi-key Lua script to work in Redis Cluster.
     */
    private static final String KEY_PREFIX =
            "storeapp:auth-rate-limit:v1:{auth}";

    /*
     * Implements exact sliding-window request limits.
     *
     * Redis sorted sets store timestamps of accepted requests.
     *
     * Redis TIME is used instead of coordinator clocks.
     *
     * Every bucket is checked and updated in one atomic Lua execution.
     *
     * Rejected requests do not consume capacity in other buckets.
     */
    private static final String RATE_LIMIT_LUA = """
            local redisTime = redis.call('TIME')

            local nowMs =
                tonumber(redisTime[1]) * 1000
                + math.floor(tonumber(redisTime[2]) / 1000)

            local maxRetryAfterMs = 0

            -- One unique request identifier is shared across all buckets.
            local requestId = ARGV[(#KEYS * 2) + 1]

            if not requestId or requestId == '' then
                return redis.error_reply('Missing request identifier')
            end

            -- First clean expired records and check every bucket.
            for i = 1, #KEYS do

                local limit = tonumber(ARGV[(i - 1) * 2 + 1])
                local windowMs = tonumber(ARGV[(i - 1) * 2 + 2])

                if not limit or not windowMs
                    or limit < 1 or windowMs < 1 then

                    return redis.error_reply(
                        'Invalid authentication rate-limit configuration'
                    )
                end

                -- Remove requests outside this bucket's sliding window.
                redis.call(
                    'ZREMRANGEBYSCORE',
                    KEYS[i],
                    '-inf',
                    nowMs - windowMs
                )

                local currentCount =
                    tonumber(redis.call('ZCARD', KEYS[i]))

                if currentCount >= limit then

                    -- The oldest accepted request determines when
                    -- the next request can be accepted.
                    local oldest = redis.call(
                        'ZRANGE',
                        KEYS[i],
                        0,
                        0,
                        'WITHSCORES'
                    )

                    if #oldest < 2 then
                        return redis.error_reply(
                            'Invalid authentication rate-limit bucket'
                        )
                    end

                    local retryAfterMs =
                        tonumber(oldest[2]) + windowMs - nowMs

                    if retryAfterMs > maxRetryAfterMs then
                        maxRetryAfterMs = retryAfterMs
                    end
                end
            end

            -- Reject without adding an entry to any bucket.
            if maxRetryAfterMs > 0 then
                return {0, maxRetryAfterMs}
            end

            -- Every bucket allows the request. Record it atomically.
            for i = 1, #KEYS do

                local windowMs =
                    tonumber(ARGV[(i - 1) * 2 + 2])

                redis.call(
                    'ZADD',
                    KEYS[i],
                    nowMs,
                    requestId
                )

                redis.call(
                    'PEXPIRE',
                    KEYS[i],
                    windowMs
                )
            end

            return {1, 0}
            """;

    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT =
            new DefaultRedisScript<>(
                    RATE_LIMIT_LUA,
                    List.class
            );

    private final StringRedisTemplate redisTemplate;

    private final SecretKeySpec hmacKey;

    private final BucketPolicy loginIpPolicy;
    private final BucketPolicy loginIpEmailPolicy;

    private final BucketPolicy registrationIpPolicy;
    private final BucketPolicy registrationIpEmailPolicy;

    public AuthRateLimitService(
            StringRedisTemplate redisTemplate,

            @Value("${storeapp.auth.rate-limit.hmac-secret:}")
            String encodedHmacSecret,

            @Value("${storeapp.auth.rate-limit.login.ip.max-requests:60}")
            int loginIpLimit,

            @Value("${storeapp.auth.rate-limit.login.ip.window:5m}")
            Duration loginIpWindow,

            @Value("${storeapp.auth.rate-limit.login.ip-email.max-requests:10}")
            int loginIpEmailLimit,

            @Value("${storeapp.auth.rate-limit.login.ip-email.window:15m}")
            Duration loginIpEmailWindow,

            @Value("${storeapp.auth.rate-limit.registration.ip.max-requests:10}")
            int registrationIpLimit,

            @Value("${storeapp.auth.rate-limit.registration.ip.window:1h}")
            Duration registrationIpWindow,

            @Value("${storeapp.auth.rate-limit.registration.ip-email.max-requests:3}")
            int registrationIpEmailLimit,

            @Value("${storeapp.auth.rate-limit.registration.ip-email.window:1h}")
            Duration registrationIpEmailWindow
    ) {

        this.redisTemplate = redisTemplate;

        this.hmacKey = createHmacKey(encodedHmacSecret);

        this.loginIpPolicy = createPolicy(
                loginIpLimit,
                loginIpWindow
        );

        this.loginIpEmailPolicy = createPolicy(
                loginIpEmailLimit,
                loginIpEmailWindow
        );

        this.registrationIpPolicy = createPolicy(
                registrationIpLimit,
                registrationIpWindow
        );

        this.registrationIpEmailPolicy = createPolicy(
                registrationIpEmailLimit,
                registrationIpEmailWindow
        );
    }

    /**
     * Checks and records a login request.
     *
     * Returns:
     * - 0 when the request is allowed.
     * - Retry-After seconds when the request is rejected.
     */
    public long checkLogin(
            HttpServletRequest request,
            String email
    ) {

        String ip = getClientIp(request);
        String normalizedEmail = normalizeEmail(email);

        return checkAndRecord(
                List.of(
                        new BucketRequest(
                                createKey(
                                        "login",
                                        "ip",
                                        ip
                                ),
                                loginIpPolicy
                        ),

                        new BucketRequest(
                                createKey(
                                        "login",
                                        "ip-email",
                                        ip + "\u0000" + normalizedEmail
                                ),
                                loginIpEmailPolicy
                        )
                )
        );
    }

    /**
     * Checks and records a registration request.
     */
    public long checkRegistration(
            HttpServletRequest request,
            String email
    ) {

        String ip = getClientIp(request);
        String normalizedEmail = normalizeEmail(email);

        return checkAndRecord(
                List.of(
                        new BucketRequest(
                                createKey(
                                        "registration",
                                        "ip",
                                        ip
                                ),
                                registrationIpPolicy
                        ),

                        new BucketRequest(
                                createKey(
                                        "registration",
                                        "ip-email",
                                        ip + "\u0000" + normalizedEmail
                                ),
                                registrationIpEmailPolicy
                        )
                )
        );
    }

    /**
     * Executes all configured limits in a single Redis Lua operation.
     */
    private long checkAndRecord(
            List<BucketRequest> buckets
    ) {

        List<String> keys = new ArrayList<>();
        List<String> arguments = new ArrayList<>();

        for (BucketRequest bucket : buckets) {

            keys.add(bucket.key());

            arguments.add(
                    Integer.toString(
                            bucket.policy().maxRequests()
                    )
            );

            arguments.add(
                    Long.toString(
                            bucket.policy().windowMillis()
                    )
            );
        }

        // Distinguish requests arriving during the same millisecond.
        arguments.add(UUID.randomUUID().toString());

        List<?> result;

        try {

            result = redisTemplate.execute(
                    RATE_LIMIT_SCRIPT,
                    keys,
                    arguments.toArray()
            );

        } catch (DataAccessException exception) {

            // Fail closed if Redis cannot enforce authentication limits.
            log.error(
                    "Redis authentication rate limiting failed. "
                            + "Rejecting the authentication request.",
                    exception
            );

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Authentication is temporarily unavailable"
            );
        }

        if (result == null
                || result.size() != 2
                || !(result.get(0) instanceof Number allowed)
                || !(result.get(1) instanceof Number retryAfterMs)) {

            log.error(
                    "Redis returned an invalid authentication "
                            + "rate-limit result."
            );

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Authentication is temporarily unavailable"
            );
        }

        if (allowed.longValue() == 1) {
            return 0;
        }

        if (allowed.longValue() != 0) {

            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "Authentication is temporarily unavailable"
            );
        }

        // Round up so Retry-After never tells clients to retry too early.
        return Math.max(
                1,
                (retryAfterMs.longValue() + 999) / 1000
        );
    }

    /**
     * Builds a Redis key without exposing the original identifier.
     */
    private String createKey(
            String operation,
            String dimension,
            String identifier
    ) {

        String payload =
                operation + "\u0000"
                        + dimension + "\u0000"
                        + identifier;

        return KEY_PREFIX
                + ":"
                + operation
                + ":"
                + dimension
                + ":"
                + fingerprint(payload);
    }

    /**
     * Creates an HMAC-SHA256 fingerprint.
     */
    private String fingerprint(String value) {

        try {

            Mac mac = Mac.getInstance("HmacSHA256");

            mac.init(hmacKey);

            byte[] digest = mac.doFinal(
                    value.getBytes(StandardCharsets.UTF_8)
            );

            return HexFormat.of().formatHex(digest);

        } catch (GeneralSecurityException exception) {

            throw new IllegalStateException(
                    "Could not calculate authentication rate-limit key",
                    exception
            );
        }
    }

    /**
     * Reads the direct network peer address.
     *
     * We deliberately do not trust X-Forwarded-For because clients
     * can spoof it unless a trusted proxy is configured.
     */
    private String getClientIp(
            HttpServletRequest request
    ) {

        String ip = request.getRemoteAddr();

        if (ip == null || ip.isBlank()) {

            throw new IllegalStateException(
                    "Could not determine the client IP address"
            );
        }

        return ip.trim();
    }

    private String normalizeEmail(String email) {

        if (email == null || email.isBlank()) {

            throw new IllegalArgumentException(
                    "Email cannot be empty"
            );
        }

        return email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The HMAC key must be a Base64-encoded key containing
     * at least 256 bits of random data.
     */
    private static SecretKeySpec createHmacKey(
            String encodedSecret
    ) {

        if (encodedSecret == null || encodedSecret.isBlank()) {

            throw new IllegalStateException(
                    "STOREAPP_AUTH_RATE_LIMIT_HMAC_SECRET must be configured"
            );
        }

        final byte[] keyBytes;

        try {

            keyBytes = Base64.getDecoder().decode(
                    encodedSecret.trim()
            );

        } catch (IllegalArgumentException exception) {

            throw new IllegalStateException(
                    "Authentication rate-limit secret must be Base64 encoded",
                    exception
            );
        }

        if (keyBytes.length < 32) {

            Arrays.fill(keyBytes, (byte) 0);

            throw new IllegalStateException(
                    "Authentication rate-limit secret must contain "
                            + "at least 32 random bytes"
            );
        }

        SecretKeySpec key = new SecretKeySpec(
                keyBytes,
                "HmacSHA256"
        );

        Arrays.fill(keyBytes, (byte) 0);

        return key;
    }

    private static BucketPolicy createPolicy(
            int maxRequests,
            Duration window
    ) {

        if (maxRequests < 1
                || window == null
                || window.isNegative()
                || window.isZero()) {

            throw new IllegalArgumentException(
                    "Invalid authentication rate-limit configuration"
            );
        }

        long windowMillis = window.toMillis();

        if (windowMillis < 1) {

            throw new IllegalArgumentException(
                    "Rate-limit window must be at least one millisecond"
            );
        }

        return new BucketPolicy(
                maxRequests,
                windowMillis
        );
    }

    private record BucketPolicy(
            int maxRequests,
            long windowMillis
    ) {
    }

    private record BucketRequest(
            String key,
            BucketPolicy policy
    ) {
    }
}