package com.stranger.application.authentication.security;

import com.stranger.application.authentication.config.SessionSecurityConfig;

import jakarta.servlet.http.HttpSession;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = PrometheusSecurityConfigTest.TestConfiguration.class)
@TestPropertySource(properties = {
        "PROMETHEUS_USERNAME=storeapp-prometheus-test",
        "PROMETHEUS_PASSWORD=test-prometheus-password"
})
class PrometheusSecurityConfigTest {

    private static final String METRICS_ENDPOINT =
            "/actuator/prometheus";

    @Autowired
    private WebApplicationContext applicationContext;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {

        // Build MockMvc with the actual Spring Security filter chains.
        mockMvc = MockMvcBuilders
                .webAppContextSetup(applicationContext)
                .apply(
                        org.springframework.security.test.web.servlet.setup
                                .SecurityMockMvcConfigurers.springSecurity()
                )
                .build();
    }

    @Test
    void shouldRejectUnauthenticatedMetricsRequest() throws Exception {

        mockMvc.perform(get(METRICS_ENDPOINT))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldAllowPrometheusServiceAccount() throws Exception {

        mockMvc.perform(
                        get(METRICS_ENDPOINT)
                                .with(httpBasic(
                                        "storeapp-prometheus-test",
                                        "test-prometheus-password"
                                ))
                )
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectIncorrectPrometheusPassword() throws Exception {

        mockMvc.perform(
                        get(METRICS_ENDPOINT)
                                .with(httpBasic(
                                        "storeapp-prometheus-test",
                                        "incorrect-password"
                                ))
                )
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectOrdinaryAuthenticatedUser() throws Exception {

        // Create a session representing an ordinary StoreApp user.
        HttpSession session = createAuthenticatedSession("ROLE_USER");

        mockMvc.perform(
                        get(METRICS_ENDPOINT)
                                .session(
                                        (org.springframework.mock.web.MockHttpSession)
                                                session
                                )
                )
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAllowExistingAdminSession() throws Exception {

        // Create an existing StoreApp ADMIN session.
        HttpSession session = createAuthenticatedSession("ROLE_ADMIN");

        mockMvc.perform(
                        get(METRICS_ENDPOINT)
                                .session(
                                        (org.springframework.mock.web.MockHttpSession)
                                                session
                                )
                )
                .andExpect(status().isOk());
    }

    @Test
    void shouldAllowOnlyGetRequestsToMetricsEndpoint() throws Exception {

        mockMvc.perform(
                        org.springframework.test.web.servlet.request
                                .MockMvcRequestBuilders.post(METRICS_ENDPOINT)
                                .with(httpBasic(
                                        "storeapp-prometheus-test",
                                        "test-prometheus-password"
                                ))
                )
                .andExpect(status().isForbidden());
    }

    // Create an HTTP session containing an authenticated StoreApp principal.
    private HttpSession createAuthenticatedSession(String authority) {

        org.springframework.mock.web.MockHttpSession session =
                new org.springframework.mock.web.MockHttpSession();

        SecurityContext context =
                SecurityContextHolder.createEmptyContext();

        context.setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "test-user",
                        null,
                        List.of(new SimpleGrantedAuthority(authority))
                )
        );

        session.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                context
        );

        return session;
    }

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({
            PrometheusSecurityConfig.class,
            SecurityConfig.class,
            SessionSecurityConfig.class
    })
    static class TestConfiguration {

        @Bean
        PasswordEncoder passwordEncoder() {
            return new BCryptPasswordEncoder(4);
        }

        @Bean
        CorsConfigurationSource corsConfigurationSource() {

            // No cross-origin access is needed by these security tests.
            return request -> new CorsConfiguration();
        }

        @Bean
        MetricsTestController metricsTestController() {
            return new MetricsTestController();
        }
    }

    @RestController
    static class MetricsTestController {

        @GetMapping(
                value = "/actuator/prometheus",
                produces = MediaType.TEXT_PLAIN_VALUE
        )
        public String metrics() {
            return "storeapp_test_metric 1\n";
        }
    }
}