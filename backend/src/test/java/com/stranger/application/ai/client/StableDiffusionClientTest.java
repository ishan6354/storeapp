package com.stranger.application.ai.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;

import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;


/**
 * Tests Stable Diffusion HTTP communication and retry classification.
 *
 * No actual Stable Diffusion service or GPU is required.
 */
class StableDiffusionClientTest {

    private static final String STABLE_DIFFUSION_URL =
            "http://localhost:8002";

    private static final String GENERATION_ENDPOINT =
            "/api/v1/stable-diffusion/generate";

    private MockRestServiceServer mockServer;

    private StableDiffusionClient stableDiffusionClient;


    @BeforeEach
    void setUp() {

        RestClient.Builder builder = RestClient.builder();

        mockServer = MockRestServiceServer
                .bindTo(builder)
                .build();

        RestClient restClient = builder
                .baseUrl(STABLE_DIFFUSION_URL)
                .build();

        stableDiffusionClient = new StableDiffusionClient(restClient);
    }


    // ============================================================
    // CONNECTION FAILURES: RETRYABLE
    // ============================================================

    @Test
    void generate_shouldMarkConnectionRefusedAsRetryable() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new ConnectException("Connection refused.")
                );

        assertTrue(exception.isRetryable());
    }


    @Test
    void generate_shouldMarkConnectionTimeoutAsRetryable() {

        // HttpConnectTimeoutException extends HttpTimeoutException.
        // The client must recognize this as a connection failure first.
        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new HttpConnectTimeoutException(
                                "Connection timed out."
                        )
                );

        assertTrue(exception.isRetryable());
    }


    @Test
    void generate_shouldMarkUnknownHostAsRetryable() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new UnknownHostException("Host not found.")
                );

        assertTrue(exception.isRetryable());
    }


    @Test
    void generate_shouldMarkNoRouteToHostAsRetryable() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new NoRouteToHostException("No route to host.")
                );

        assertTrue(exception.isRetryable());
    }


    // ============================================================
    // RESPONSE/READ TIMEOUTS: NOT RETRYABLE
    // ============================================================

    @Test
    void generate_shouldNotRetryGenericHttpTimeout() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new HttpTimeoutException("Request timed out.")
                );

        assertFalse(exception.isRetryable());
    }


    @Test
    void generate_shouldNotRetrySocketReadTimeout() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new SocketTimeoutException("Read timed out.")
                );

        assertFalse(exception.isRetryable());
    }


    @Test
    void generate_shouldNotRetryUnknownTransportFailure() {

        StableDiffusionClientException exception =
                executeWithTransportFailure(
                        new IOException("Unclassified I/O failure.")
                );

        assertFalse(exception.isRetryable());
    }


    // ============================================================
    // HTTP STATUS CODES
    // ============================================================

    @Test
    void generate_shouldMarkHttp503AsRetryable() {

        StableDiffusionClientException exception =
                executeWithHttpStatus(HttpStatus.SERVICE_UNAVAILABLE);

        assertTrue(exception.isRetryable());
    }


    @Test
    void generate_shouldIdentifyGeneratorBusySeparately() {

        org.springframework.http.HttpHeaders headers =
                new org.springframework.http.HttpHeaders();

        headers.set(
                "X-StoreApp-Error-Code",
                "GENERATOR_BUSY"
        );

        mockServer.expect(
                        requestTo(
                                STABLE_DIFFUSION_URL + GENERATION_ENDPOINT
                        )
                )
                .andExpect(method(HttpMethod.POST))
                .andRespond(
                        withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                                .headers(headers)
                );

        StableDiffusionGeneratorBusyException exception =
                assertThrows(
                        StableDiffusionGeneratorBusyException.class,
                        this::generate
                );

        org.junit.jupiter.api.Assertions.assertNotNull(
                exception.getCause()
        );

        mockServer.verify();
    }

    @Test
    void generate_shouldNotMarkHttp500AsRetryable() {

        StableDiffusionClientException exception =
                executeWithHttpStatus(HttpStatus.INTERNAL_SERVER_ERROR);

        assertFalse(exception.isRetryable());
    }


    // ============================================================
    // TEST HELPERS
    // ============================================================

    private StableDiffusionClientException executeWithTransportFailure(
            IOException failure
    ) {

        mockServer.expect(
                        requestTo(
                                STABLE_DIFFUSION_URL + GENERATION_ENDPOINT
                        )
                )
                .andExpect(method(HttpMethod.POST))
                .andRespond(withException(failure));

        StableDiffusionClientException exception = assertThrows(
                StableDiffusionClientException.class,
                this::generate
        );

        mockServer.verify();

        return exception;
    }


    private StableDiffusionClientException executeWithHttpStatus(
            HttpStatus status
    ) {

        mockServer.expect(
                        requestTo(
                                STABLE_DIFFUSION_URL + GENERATION_ENDPOINT
                        )
                )
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(status));

        StableDiffusionClientException exception = assertThrows(
                StableDiffusionClientException.class,
                this::generate
        );

        mockServer.verify();

        return exception;
    }


    private void generate() {

        stableDiffusionClient.generate(
                "A landscape with mountains",
                "",
                20,
                7.5,
                null,
                true
        );
    }
}