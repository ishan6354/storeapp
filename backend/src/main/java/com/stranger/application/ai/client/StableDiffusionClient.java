package com.stranger.application.ai.client;

import com.stranger.application.ai.dto.response.StableDiffusionGenerationResponse;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.InterruptedIOException;

import java.math.BigDecimal;
import java.math.RoundingMode;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HTTP client for the StoreApp Stable Diffusion FastAPI service.
 *
 * Requests text-to-image generation and validates the returned PNG.
 *
 * This client does not persist files or create StoreApp objects.
 */
@Slf4j
@Service
public class StableDiffusionClient {

    private static final String GENERATION_ENDPOINT =
            "/api/v1/stable-diffusion/generate";

    private static final int MAX_PROMPT_LENGTH = 2000;

    private static final int MAX_PREVIEW_BYTES =
            20 * 1024 * 1024;

    private static final int EXPECTED_WIDTH = 512;

    private static final int EXPECTED_HEIGHT = 512;

    private static final byte[] PNG_SIGNATURE = {
            (byte) 0x89,
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A
    };

    private final RestClient restClient;


    public StableDiffusionClient(
            @Qualifier("stableDiffusionRestClient")
            RestClient restClient
    ) {
        this.restClient = restClient;
    }


    /**
     * Requests a text-to-image generation.
     *
     * The returned response contains validated PNG bytes and metadata.
     */
    public StableDiffusionGenerationResponse generate(
            String prompt,
            String negativePrompt,
            int numInferenceSteps,
            double guidanceScale,
            Long seed,
            boolean classifierFreeGuidance
    ) {

        validateRequest(
                prompt,
                negativePrompt,
                numInferenceSteps,
                guidanceScale,
                seed
        );

        String normalizedPrompt = prompt.trim();

        String normalizedNegativePrompt =
                negativePrompt == null
                        ? ""
                        : negativePrompt.trim();

        // Use explicit FastAPI field names.
        Map<String, Object> requestBody = new LinkedHashMap<>();

        requestBody.put("prompt", normalizedPrompt);
        requestBody.put("negative_prompt", normalizedNegativePrompt);
        requestBody.put("num_inference_steps", numInferenceSteps);
        requestBody.put("guidance_scale", guidanceScale);
        requestBody.put("seed", seed);
        requestBody.put(
                "classifier_free_guidance",
                classifierFreeGuidance
        );

        try {

            log.info(
                    "Sending Stable Diffusion generation request. Steps: {}, seed supplied: {}",
                    numInferenceSteps,
                    seed != null
            );

            ResponseEntity<byte[]> response = restClient

                    .post()

                    .uri(GENERATION_ENDPOINT)

                    .contentType(MediaType.APPLICATION_JSON)

                    .accept(MediaType.IMAGE_PNG)

                    .body(requestBody)

                    .retrieve()

                    .toEntity(byte[].class);

            byte[] pngBytes = response.getBody();

            validatePngResponse(
                    response.getHeaders(),
                    pngBytes
            );

            long generationSeed = parseLongHeader(
                    response.getHeaders(),
                    "X-Generation-Seed"
            );

            long generationDurationMs = parseDurationHeader(
                    response.getHeaders()
            );

            int width = parseIntegerHeader(
                    response.getHeaders(),
                    "X-Image-Width"
            );

            int height = parseIntegerHeader(
                    response.getHeaders(),
                    "X-Image-Height"
            );

            // Validate response metadata against the actual PNG.
            int actualWidth = readPngInteger(pngBytes, 16);
            int actualHeight = readPngInteger(pngBytes, 20);

            if (width != actualWidth || height != actualHeight) {
                throw new StableDiffusionClientException(
                        "PNG dimensions do not match the response headers.",
                        false
                );
            }

            if (width != EXPECTED_WIDTH
                    || height != EXPECTED_HEIGHT) {

                throw new StableDiffusionClientException(
                        "Stable Diffusion returned unexpected image dimensions.",
                        false
                );
            }

            StableDiffusionGenerationResponse result =
                    new StableDiffusionGenerationResponse(
                            pngBytes,
                            generationSeed,
                            generationDurationMs,
                            width,
                            height
                    );

            log.info(
                    "Stable Diffusion generated a {}x{} PNG. "
                            + "Size: {} bytes. Duration: {} ms.",
                    width,
                    height,
                    pngBytes.length,
                    generationDurationMs
            );

            return result;

        } catch (StableDiffusionClientException exception) {

            throw exception;

        } catch (RestClientResponseException exception) {

            String responseBody = exception.getResponseBodyAsString();

            // Keep diagnostic logs bounded.
            if (responseBody.length() > 2000) {
                responseBody = responseBody.substring(0, 2000);
            }

            int statusCode = exception.getStatusCode().value();

            String errorCode = exception.getResponseHeaders()
                    .getFirst("X-StoreApp-Error-Code");

            if ("GENERATOR_BUSY".equals(errorCode)) {

                log.info(
                        "Stable Diffusion is busy. The generation job will be deferred."
                );

                throw new StableDiffusionGeneratorBusyException(
                        "Stable Diffusion generator is busy.",
                        exception
                );
            }

            boolean retryable = exception.getStatusCode().value() == 503;

            log.error(
                    "Stable Diffusion returned HTTP {}. Response: {}",
                    statusCode,
                    responseBody
            );

            throw new StableDiffusionClientException(
                    "Stable Diffusion returned HTTP status " + statusCode + ".",
                    exception,
                    retryable
            );

        } catch (RestClientException exception) {

            boolean retryable =
                    isRetryableTransportFailure(exception);

            log.error(
                    "Could not communicate with Stable Diffusion. Retryable: {}.",
                    retryable,
                    exception
            );

            throw new StableDiffusionClientException(
                    "Stable Diffusion service is temporarily unavailable.",
                    exception,
                    retryable
            );
        }
    }


    /**
     * Determines whether a transport failure occurred while establishing
     * a connection, before generation could be accepted by the service.
     *
     * Read timeouts are deliberately non-retryable because the remote
     * generation may still be running after the caller stops waiting.
     */
    private boolean isRetryableTransportFailure(Throwable exception) {

        // Check connection-specific failures first.
        // HttpConnectTimeoutException extends HttpTimeoutException.
        for (Throwable cause = exception;
             cause != null;
             cause = cause.getCause()) {

            if (cause instanceof HttpConnectTimeoutException
                    || cause instanceof ConnectException
                    || cause instanceof NoRouteToHostException
                    || cause instanceof UnknownHostException) {

                return true;
            }
        }

        // A response/read timeout does not establish whether the
        // remote generation completed or is still executing.
        for (Throwable cause = exception;
             cause != null;
             cause = cause.getCause()) {

            if (cause instanceof HttpTimeoutException
                    || cause instanceof InterruptedIOException) {

                return false;
            }
        }

        // Unknown transport failures are not automatically retried.
        return false;
    }

    /**
     * Validates request parameters against the Python API contract.
     */
    private void validateRequest(
            String prompt,
            String negativePrompt,
            int numInferenceSteps,
            double guidanceScale,
            Long seed
    ) {

        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException(
                    "Generation prompt cannot be empty."
            );
        }

        if (prompt.trim().length() > MAX_PROMPT_LENGTH) {
            throw new IllegalArgumentException(
                    "Generation prompt cannot exceed 2000 characters."
            );
        }

        if (negativePrompt != null
                && negativePrompt.length() > MAX_PROMPT_LENGTH) {

            throw new IllegalArgumentException(
                    "Negative prompt cannot exceed 2000 characters."
            );
        }

        if (numInferenceSteps < 1 || numInferenceSteps > 100) {
            throw new IllegalArgumentException(
                    "Inference steps must be between 1 and 100."
            );
        }

        if (!Double.isFinite(guidanceScale)
                || guidanceScale < 0
                || guidanceScale > 20) {

            throw new IllegalArgumentException(
                    "Guidance scale must be between 0 and 20."
            );
        }

        if (seed != null && seed < 0) {
            throw new IllegalArgumentException(
                    "Generation seed cannot be negative."
            );
        }
    }


    /**
     * Validates the PNG response content type, size and file signature.
     */
    private void validatePngResponse(
            HttpHeaders headers,
            byte[] pngBytes
    ) {

        MediaType contentType = headers.getContentType();

        if (contentType == null
                || !"image".equalsIgnoreCase(contentType.getType())
                || !"png".equalsIgnoreCase(contentType.getSubtype())) {

            throw new StableDiffusionClientException(
                    "Stable Diffusion did not return image/png content.",
                    false
            );
        }

        if (pngBytes == null || pngBytes.length == 0) {
            throw new StableDiffusionClientException(
                    "Stable Diffusion returned an empty image.",
                    false
            );
        }

        if (pngBytes.length > MAX_PREVIEW_BYTES) {
            throw new StableDiffusionClientException(
                    "Generated PNG exceeds the 20 MiB response limit.",
                    false
            );
        }

        if (pngBytes.length < 24) {
            throw new StableDiffusionClientException(
                    "Generated PNG is too small to contain a valid IHDR.",
                    false
            );
        }

        // Verify the eight-byte PNG signature.
        for (int index = 0; index < PNG_SIGNATURE.length; index++) {

            if (pngBytes[index] != PNG_SIGNATURE[index]) {
                throw new StableDiffusionClientException(
                        "Stable Diffusion returned invalid PNG signature bytes.",
                        false
                );
            }
        }

        // IHDR must be the first PNG chunk and contain 13 bytes.
        int ihdrLength = readPngInteger(pngBytes, 8);

        if (ihdrLength != 13
                || pngBytes[12] != 0x49
                || pngBytes[13] != 0x48
                || pngBytes[14] != 0x44
                || pngBytes[15] != 0x52) {

            throw new StableDiffusionClientException(
                    "Generated PNG has an invalid IHDR chunk.",
                    false
            );
        }
    }


    /**
     * Reads an unsigned PNG integer from four big-endian bytes.
     *
     * The current API only accepts positive 512x512 dimensions,
     * so the result must fit inside a Java signed integer.
     */
    private int readPngInteger(byte[] bytes, int offset) {

        long value = Integer.toUnsignedLong(
                ByteBuffer.wrap(bytes, offset, Integer.BYTES)
                        .order(ByteOrder.BIG_ENDIAN)
                        .getInt()
        );

        if (value > Integer.MAX_VALUE) {
            throw new StableDiffusionClientException(
                    "PNG contains an unsupported integer value.",
                    false
            );
        }

        return (int) value;
    }


    /**
     * Reads and validates a mandatory response header as a long.
     */
    private long parseLongHeader(
            HttpHeaders headers,
            String headerName
    ) {

        String value = headers.getFirst(headerName);

        if (value == null || value.isBlank()) {
            throw new StableDiffusionClientException(
                    "Stable Diffusion response is missing " + headerName + ".",
                    false
            );
        }

        try {

            long parsed = Long.parseLong(value);

            if (parsed < 0) {
                throw new NumberFormatException("Negative value.");
            }

            return parsed;

        } catch (NumberFormatException exception) {

            throw new StableDiffusionClientException(
                    "Stable Diffusion returned an invalid " + headerName + ".",
                    exception,
                    false
            );
        }
    }


    /**
     * Reads and validates a mandatory response header as an integer.
     */
    private int parseIntegerHeader(
            HttpHeaders headers,
            String headerName
    ) {

        long parsed = parseLongHeader(headers, headerName);

        if (parsed > Integer.MAX_VALUE) {
            throw new StableDiffusionClientException(
                    "Stable Diffusion returned an oversized " + headerName + ".",
                    false
            );
        }

        return (int) parsed;
    }


    /**
     * Converts the generation-time response header from seconds to ms.
     */
    private long parseDurationHeader(HttpHeaders headers) {

        String value = headers.getFirst(
                "X-Generation-Time-Seconds"
        );

        if (value == null || value.isBlank()) {
            throw new StableDiffusionClientException(
                    "Stable Diffusion response is missing generation duration.",
                    false
            );
        }

        try {

            BigDecimal seconds = new BigDecimal(value);

            if (seconds.signum() < 0) {
                throw new NumberFormatException(
                        "Generation duration cannot be negative."
                );
            }

            return seconds
                    .movePointRight(3)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact();

        } catch (NumberFormatException | ArithmeticException exception) {

            throw new StableDiffusionClientException(
                    "Stable Diffusion returned an invalid generation duration.",
                    exception,
                    false
            );
        }
    }
}