package com.stranger.application.ai.client;

import com.stranger.application.ai.dto.response.VlmInferenceResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.hamcrest.Matchers.containsString;

import static org.junit.jupiter.api.Assertions.*;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;

import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;


/**
 * Tests communication between StoreApp and the FastAPI VLM service.
 *
 * No actual FastAPI server or PaliGemma model is required.
 *
 * MockRestServiceServer intercepts HTTP requests and returns
 * controlled responses.
 */
class VlmClientTest {

    private static final String VLM_URL = "http://localhost:8000";

    private static final String INFERENCE_ENDPOINT =
            "/api/v1/vlm/generate";

    private static final byte[] IMAGE_BYTES = {
            (byte) 0xFF,
            (byte) 0xD8,
            (byte) 0xFF,
            0x00,
            0x01
    };

    private MockRestServiceServer mockServer;

    private VlmClient vlmClient;


    @BeforeEach
    void setUp() {

        // Create the RestClient builder used by the real VlmClient.
        RestClient.Builder builder = RestClient.builder();

        // Intercept HTTP requests made through this builder.
        mockServer = MockRestServiceServer
                .bindTo(builder)
                .build();

        // Build the HTTP client with the FastAPI base URL.
        RestClient restClient = builder
                .baseUrl(VLM_URL)
                .build();

        // Construct the actual VLM client.
        vlmClient = new VlmClient(restClient);
    }


    // ============================================================
    // TEST 1: SUCCESSFUL IMAGE ANALYSIS
    // ============================================================

    @Test
    void analyzeImage_shouldReturnGeneratedAnswer() {

        // Arrange: mock a successful FastAPI JSON response.
        mockServer.expect(
                        requestTo(VLM_URL + INFERENCE_ENDPOINT)
                )
                .andExpect(method(HttpMethod.POST))

                // Verify that the request uses multipart/form-data.
                .andExpect(
                        content().contentTypeCompatibleWith(
                                MediaType.MULTIPART_FORM_DATA
                        )
                )

                // Verify that the image part exists.
                .andExpect(
                        content().string(
                                containsString("name=\"image\"")
                        )
                )

                // Verify that the prompt is included.
                .andExpect(
                        content().string(
                                containsString("Describe this image.")
                        )
                )

                // Return the same response structure as FastAPI.
                .andRespond(
                        withSuccess(
                                """
                                {
                                    "answer": "A cat sitting on a chair.",
                                    "generation_time_seconds": 41.638
                                }
                                """,
                                MediaType.APPLICATION_JSON
                        )
                );


        // Act: send the image-analysis request.
        VlmInferenceResponse response =
                vlmClient.analyzeImage(
                        IMAGE_BYTES,
                        "cat.jpg",
                        "image/jpeg",
                        "Describe this image.",
                        100,
                        0.8,
                        0.9,
                        false
                );


        // Assert: verify the generated answer.
        assertNotNull(response);

        assertEquals(
                "A cat sitting on a chair.",
                response.answer()
        );

        assertEquals(
                41.638,
                response.generationTimeSeconds(),
                0.001
        );

        mockServer.verify();
    }


    // ============================================================
    // TEST 2: FASTAPI RETURNS HTTP 503
    // ============================================================

    @Test
    void analyzeImage_shouldThrowExceptionWhenVlmIsUnavailable() {

        // Arrange: simulate an unavailable FastAPI service.
        mockServer.expect(
                        requestTo(VLM_URL + INFERENCE_ENDPOINT)
                )
                .andExpect(method(HttpMethod.POST))
                .andRespond(
                        withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                );


        // Act and assert: HTTP 503 must become VlmClientException.
        VlmClientException exception = assertThrows(
                VlmClientException.class,
                () -> vlmClient.analyzeImage(
                        IMAGE_BYTES,
                        "cat.jpg",
                        "image/jpeg",
                        "Describe this image.",
                        100,
                        0.8,
                        0.9,
                        false
                )
        );

        assertTrue(
                exception.getMessage().contains(
                        "unsuccessful HTTP response"
                )
        );

        mockServer.verify();
    }


    // ============================================================
    // TEST 3: EMPTY IMAGE
    // ============================================================

    @Test
    void analyzeImage_shouldRejectEmptyImageBeforeHttpRequest() {

        // Act: send an empty image.
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> vlmClient.analyzeImage(
                        new byte[0],
                        "empty.jpg",
                        "image/jpeg",
                        "Describe this image.",
                        100,
                        0.8,
                        0.9,
                        false
                )
        );

        // Assert: local validation rejected the request.
        assertEquals(
                "Image cannot be empty.",
                exception.getMessage()
        );

        // No HTTP request should have been made.
        mockServer.verify();
    }


    // ============================================================
    // TEST 4: INVALID GENERATION PARAMETERS
    // ============================================================

    @Test
    void analyzeImage_shouldRejectInvalidGenerationParameters() {

        // Act: temperature cannot exceed 2.
        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> vlmClient.analyzeImage(
                        IMAGE_BYTES,
                        "cat.jpg",
                        "image/jpeg",
                        "Describe this image.",
                        100,
                        3.0,
                        0.9,
                        false
                )
        );

        // Assert: invalid parameters are rejected.
        assertEquals(
                "Temperature must be greater than 0 and at most 2.",
                exception.getMessage()
        );

        // No HTTP request should have been made.
        mockServer.verify();
    }
}