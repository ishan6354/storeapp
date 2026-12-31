package com.stranger.application.authentication.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.cors.CorsConfigurationSource;

import jakarta.servlet.http.HttpServletResponse;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            SecurityContextRepository securityContextRepository,
            CorsConfigurationSource corsConfigurationSource,
            CsrfTokenRepository csrfTokenRepository
    ) throws Exception {

        http

                // Use our centralized HTTP CORS configuration.
                .cors(cors ->
                        cors.configurationSource(corsConfigurationSource)
                )
                // Store CSRF tokens in the Redis-backed HTTP session.
                .csrf(csrf ->
                        csrf.csrfTokenRepository(csrfTokenRepository)
                )

                // Use the same SecurityContextRepository as AuthController.
                // This allows authentication to persist between requests.
                .securityContext(context ->
                        context.securityContextRepository(securityContextRepository)
                )

                // Use server-side sessions instead of stateless JWT authentication.
                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.IF_REQUIRED
                        )
                )

                // Define which endpoints are public and which require login.
                .authorizeHttpRequests(authorize -> authorize

                        // Browser CORS preflight requests must reach the CORS handler.
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()


                        /*
                         * Public TinyLink downloads.
                         *
                         * Possession of a valid sharing code provides
                         * access, so a login is not required.
                         *
                         * Only GET requests are permitted publicly.
                         */
                        .requestMatchers(HttpMethod.GET, "/s/**").permitAll()



                        // Users must be able to register, log in, and obtain a CSRF token.
                        .requestMatchers(
                                "/api/auth/register",
                                "/api/auth/login",
                                "/api/auth/csrf"
                        ).permitAll()

                        // Allow health checks without requiring an application login.
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/info"
                        ).permitAll()

                        // Everything else requires an authenticated session.
                        // AI usage reporting is restricted to administrators.
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")

                        .anyRequest().authenticated()
                )

                // Return HTTP status codes instead of redirecting API clients.
                .exceptionHandling(exceptions -> exceptions

                        // No valid authenticated session.
                        .authenticationEntryPoint((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json");
                            response.getWriter().write(
                                    "{\"error\":\"unauthorized\",\"message\":\"Authentication required\"}"
                            );
                        })

                        // Authenticated user lacks permission.
                        .accessDeniedHandler((request, response, exception) -> {
                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json");
                            response.getWriter().write(
                                    "{\"error\":\"forbidden\",\"message\":\"Access denied\"}"
                            );
                        })
                )

                // Configure server-side logout.
                .logout(logout -> logout

                        .logoutUrl("/api/auth/logout")

                        // Invalidate the Redis-backed HTTP session.
                        .invalidateHttpSession(true)

                        // Clear the current authentication.
                        .clearAuthentication(true)

                        // Remove the browser's session cookie.
                        .deleteCookies("STOREAPP_SESSION")

                        // Return HTTP 204 when logout succeeds.
                        .logoutSuccessHandler((request, response, authentication) ->
                                response.setStatus(HttpServletResponse.SC_NO_CONTENT)
                        )
                );

        // CSRF protection remains ENABLED.
        // We deliberately do not disable it because authentication
        // relies on browser cookies.

        return http.build();
    }
}