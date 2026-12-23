package com.stranger.application.authentication.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;

import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextRepository;

@Configuration
public class PrometheusSecurityConfig {

    /*
     * This security chain applies only to the Prometheus metrics endpoint.
     *
     * Order 1 ensures that it is evaluated before the general
     * StoreApp browser-authentication security chain.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain prometheusSecurityFilterChain(
            HttpSecurity http,
            PasswordEncoder passwordEncoder,
            SecurityContextRepository securityContextRepository,
            @Value("${PROMETHEUS_USERNAME}") String username,
            @Value("${PROMETHEUS_PASSWORD}") String password
    ) throws Exception {

        // Reject missing or empty service credentials.
        if (username.isBlank() || password.isBlank()) {
            throw new IllegalStateException(
                    "Prometheus credentials must not be empty."
            );
        }

        // Create the dedicated Prometheus service account.
        UserDetails prometheusUser = User.withUsername(username)
                .password(passwordEncoder.encode(password))
                .roles("PROMETHEUS")
                .build();

        /*
         * Keep the Prometheus account separate from StoreApp users.
         *
         * Its credentials are held in memory and are not stored
         * in PostgreSQL.
         */
        InMemoryUserDetailsManager userDetailsManager =
                new InMemoryUserDetailsManager(prometheusUser);

        // Authenticate HTTP Basic credentials using BCrypt.
        DaoAuthenticationProvider authenticationProvider =
                new DaoAuthenticationProvider(userDetailsManager);

        authenticationProvider.setPasswordEncoder(passwordEncoder);

        http

                // Match only the Prometheus metrics endpoint.
                .securityMatcher("/actuator/prometheus")

                /*
                 * Reuse StoreApp's session repository.
                 *
                 * This preserves access for an existing ADMIN session.
                 */
                .securityContext(context ->
                        context.securityContextRepository(
                                securityContextRepository
                        )
                )

                // Allow authenticated Prometheus service accounts and admins.
                .authorizeHttpRequests(authorize -> authorize

                        .requestMatchers(
                                HttpMethod.GET,
                                "/actuator/prometheus"
                        ).hasAnyRole("ADMIN", "PROMETHEUS")

                        // Reject other methods on this security chain.
                        .anyRequest().denyAll()
                )

                // Register the dedicated service-account authentication provider.
                .authenticationProvider(authenticationProvider)

                // Prometheus sends its credentials using HTTP Basic authentication.
                .httpBasic(Customizer.withDefaults())

                /*
                 * Allow existing StoreApp sessions, but do not create
                 * new sessions for Prometheus scraping.
                 */
                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.NEVER
                        )
                )

                /*
                 * This chain protects a read-only GET metrics endpoint.
                 * CSRF remains enabled in the main StoreApp security chain.
                 */
                .csrf(csrf -> csrf.disable());

        return http.build();
    }
}