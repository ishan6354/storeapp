package com.stranger.storagenode.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Authenticates requests coming from the StoreApp coordinator.
 *
 * All internal storage operations require a shared secret.
 * The coordinator supplies this secret through the
 * X-StoreApp-Node-Token HTTP header.
 *
 * Requests without valid credentials are rejected before
 * reaching the storage-node controllers.
 */
@Component
public class StorageNodeAuthenticationFilter extends OncePerRequestFilter {

    private static final String AUTH_HEADER = "X-StoreApp-Node-Token";

    private static final String UNAUTHORIZED_RESPONSE =
            "{\"error\":\"unauthorized\",\"message\":\"Invalid or missing internal node token\"}";

    private final byte[] expectedToken;

    public StorageNodeAuthenticationFilter(
            @Value("${storeapp.node.shared-token}") String sharedToken
    ) {

        // Refuse to start if internal authentication is not configured.
        if (!StringUtils.hasText(sharedToken)) {
            throw new IllegalStateException(
                    "Storage-node shared token must be configured."
            );
        }

        this.expectedToken = sharedToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Protect every endpoint under /internal/v1/.
     *
     * Actuator health endpoints remain available for health monitoring.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {

        return !request.getServletPath().startsWith("/internal/v1/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {

        // Retrieve the shared secret supplied by the coordinator.
        String suppliedToken = request.getHeader(AUTH_HEADER);

        // Reject requests without the authentication header.
        if (!StringUtils.hasText(suppliedToken)) {
            rejectRequest(response);
            return;
        }

        // Compare the credentials without ordinary string equality.
        boolean authenticated = MessageDigest.isEqual(
                expectedToken,
                suppliedToken.getBytes(StandardCharsets.UTF_8)
        );

        if (!authenticated) {
            rejectRequest(response);
            return;
        }

        // Valid credentials: continue to the requested controller.
        filterChain.doFilter(request, response);
    }

    /**
     * Return HTTP 401 without exposing authentication details.
     */
    private void rejectRequest(HttpServletResponse response)
            throws IOException {

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");

        response.getWriter().write(UNAUTHORIZED_RESPONSE);
    }
}