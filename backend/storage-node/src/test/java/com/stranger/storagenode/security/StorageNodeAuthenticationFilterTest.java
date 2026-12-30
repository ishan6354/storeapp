package com.stranger.storagenode.security;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockFilterChain;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests authentication enforcement for storage-node HTTP requests.
 *
 * These tests verify that:
 *
 * 1. Requests without a token are rejected.
 * 2. Requests with an incorrect token are rejected.
 * 3. Requests with the correct token are accepted.
 * 4. Readiness monitoring remains accessible.
 * 5. Actuator health monitoring remains accessible.
 */
class StorageNodeAuthenticationFilterTest {

    private static final String VALID_TOKEN =
            "test-only-storage-node-token";

    private static final String AUTH_HEADER =
            "X-StoreApp-Node-Token";

    private StorageNodeAuthenticationFilter authenticationFilter;

    @BeforeEach
    void setUp() {

        // Create the authentication filter with a test-only shared token.
        authenticationFilter =
                new StorageNodeAuthenticationFilter(VALID_TOKEN);
    }

    /**
     * Requests without an authentication token must receive HTTP 401.
     */
    @Test
    void shouldRejectRequestWithoutToken() throws Exception {

        MockHttpServletRequest request =
                createRequest("/internal/v1/health");

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        MockFilterChain filterChain =
                new MockFilterChain();

        authenticationFilter.doFilter(
                request,
                response,
                filterChain
        );

        assertEquals(
                HttpServletResponse.SC_UNAUTHORIZED,
                response.getStatus()
        );

        assertNull(filterChain.getRequest());


    }

    /**
     * Requests containing an incorrect authentication token
     * must receive HTTP 401.
     */
    @Test
    void shouldRejectRequestWithIncorrectToken() throws Exception {

        MockHttpServletRequest request =
                createRequest("/internal/v1/health");

        request.addHeader(
                AUTH_HEADER,
                "incorrect-test-token"
        );

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        MockFilterChain filterChain =
                new MockFilterChain();

        authenticationFilter.doFilter(
                request,
                response,
                filterChain
        );

        assertEquals(
                HttpServletResponse.SC_UNAUTHORIZED,
                response.getStatus()
        );

        assertNull(filterChain.getRequest());
    }

    /**
     * Requests containing the correct authentication token
     * must continue through the filter chain.
     */
    @Test
    void shouldAllowRequestWithCorrectToken() throws Exception {

        MockHttpServletRequest request =
                createRequest("/internal/v1/health");

        request.addHeader(
                AUTH_HEADER,
                VALID_TOKEN
        );

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        MockFilterChain filterChain =
                new MockFilterChain();

        authenticationFilter.doFilter(
                request,
                response,
                filterChain
        );

        assertNotNull(filterChain.getRequest());

        assertEquals(
                HttpServletResponse.SC_OK,
                response.getStatus()
        );
    }

    /**
     * Readiness monitoring must remain accessible without
     * requiring the internal node authentication token.
     */
    @Test
    void shouldAllowReadinessEndpointWithoutToken() throws Exception {

        MockHttpServletRequest request =
                createRequest("/readyz");

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        MockFilterChain filterChain =
                new MockFilterChain();

        authenticationFilter.doFilter(
                request,
                response,
                filterChain
        );

        assertNotNull(filterChain.getRequest());
    }

    /**
     * Actuator health monitoring must remain accessible without
     * requiring the internal node authentication token.
     */
    @Test
    void shouldAllowActuatorHealthWithoutToken() throws Exception {

        MockHttpServletRequest request =
                createRequest("/actuator/health");

        MockHttpServletResponse response =
                new MockHttpServletResponse();

        MockFilterChain filterChain =
                new MockFilterChain();

        authenticationFilter.doFilter(
                request,
                response,
                filterChain
        );

        assertNotNull(filterChain.getRequest());
    }

    /**
     * Creates a mock HTTP request with an explicitly configured
     * servlet path.
     */
    private MockHttpServletRequest createRequest(String path) {

        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", path);

        request.setServletPath(path);

        return request;
    }
}