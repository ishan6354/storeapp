package com.stranger.application.authentication.service;

import org.junit.jupiter.api.Test;

import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies that authentication rate limiting fails closed
 * when Redis cannot execute the rate-limit operation.
 */
class AuthRateLimitServiceFailureTest {

    private static final String TEST_HMAC_SECRET =
            Base64.getEncoder().encodeToString(
                    new byte[32]
            );

    private AuthRateLimitService createService(
            StringRedisTemplate redisTemplate
    ) {

        return new AuthRateLimitService(
                redisTemplate,
                TEST_HMAC_SECRET,

                60,
                Duration.ofMinutes(5),

                10,
                Duration.ofMinutes(15),

                10,
                Duration.ofHours(1),

                3,
                Duration.ofHours(1)
        );
    }

    private MockHttpServletRequest createRequest() {

        MockHttpServletRequest request =
                new MockHttpServletRequest();

        request.setRemoteAddr("192.0.2.10");

        return request;
    }

    private void simulateRedisFailure(
            StringRedisTemplate redisTemplate
    ) {

        doAnswer(invocation -> {
            throw new RedisConnectionFailureException(
                    "Simulated Redis connection failure"
            );
        }).when(redisTemplate).execute(
                any(RedisScript.class),
                anyList(),
                any(Object[].class)
        );
    }

    @Test
    void shouldRejectLoginWhenRedisIsUnavailable() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        simulateRedisFailure(redisTemplate);

        AuthRateLimitService service =
                createService(redisTemplate);

        ResponseStatusException exception =
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.checkLogin(
                                createRequest(),
                                "user@example.com"
                        )
                );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        assertEquals(
                "Authentication is temporarily unavailable",
                exception.getReason()
        );
    }

    @Test
    void shouldRejectRegistrationWhenRedisIsUnavailable() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        simulateRedisFailure(redisTemplate);

        AuthRateLimitService service =
                createService(redisTemplate);

        ResponseStatusException exception =
                assertThrows(
                        ResponseStatusException.class,
                        () -> service.checkRegistration(
                                createRequest(),
                                "user@example.com"
                        )
                );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        assertEquals(
                "Authentication is temporarily unavailable",
                exception.getReason()
        );
    }
}