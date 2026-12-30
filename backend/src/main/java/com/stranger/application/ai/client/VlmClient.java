package com.stranger.application.ai.client;

import com.stranger.application.ai.dto.response.VlmInferenceResponse;

import lombok.extern.slf4j.Slf4j;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;


/**
 * HTTP client for the StoreApp Vision Language Model service.
 *
 * The actual PaliGemma model runs inside the FastAPI service.
 *
 * This class is responsible for:
 *
 * 1. Preparing image and prompt data.
 * 2. Sending multipart HTTP requests.
 * 3. Receiving generated answers.
 * 4. Converting FastAPI responses into Java objects.
 * 5. Handling communication failures.
 */
@Slf4j
@Service
public class VlmClient {

    private static final String INFERENCE_ENDPOINT =
            "/api/v1/vlm/generate";

    private static final int MAX_IMAGE_SIZE_BYTES =
            10 * 1024 * 1024;

    private final RestClient restClient;


    /**
     * Inject the dedicated VLM HTTP client.
     */
    public VlmClient(
            @Qualifier("vlmRestClient")
            RestClient restClient
    ) {
        this.restClient = restClient;
    }


    // ============================================================
    // IMAGE ANALYSIS
    // ============================================================

    /**
     * Sends an image to PaliGemma for visual analysis.
     *
     * @param imageBytes image contents
     * @param filename original image filename
     * @param contentType image MIME type
     * @param prompt question for PaliGemma
     * @param maxTokensToGenerate maximum generated tokens
     * @param temperature sampling temperature
     * @param topP nucleus sampling probability
     * @param doSample whether sampling is enabled
     * @return generated answer and inference duration
     */
    public VlmInferenceResponse analyzeImage(

            byte[] imageBytes,

            String filename,

            String contentType,

            String prompt,

            int maxTokensToGenerate,

            double temperature,

            double topP,

            boolean doSample

    ) {

        validateRequest(
                imageBytes,
                prompt,
                maxTokensToGenerate,
                temperature,
                topP
        );

        // Use a safe filename when the stored object has no name.
        String safeFilename = StringUtils.hasText(filename)
                ? filename
                : "image";

        // Prepare the multipart request.
        MultipartBodyBuilder bodyBuilder =
                new MultipartBodyBuilder();

        /*
         * ByteArrayResource represents the image bytes.
         *
         * getFilename() is important because multipart requests
         * need a filename in the Content-Disposition header.
         */
        ByteArrayResource imageResource =
                new ByteArrayResource(imageBytes) {

                    @Override
                    public String getFilename() {
                        return safeFilename;
                    }
                };

        MediaType imageMediaType =
                resolveContentType(contentType);

        bodyBuilder.part("image", imageResource)
                .filename(safeFilename)
                .contentType(imageMediaType);

        // Add the remaining FastAPI form parameters.
        bodyBuilder.part("prompt", prompt);

        bodyBuilder.part(
                "max_tokens_to_generate",
                maxTokensToGenerate
        );

        bodyBuilder.part(
                "temperature",
                temperature
        );

        bodyBuilder.part(
                "top_p",
                topP
        );

        bodyBuilder.part(
                "do_sample",
                doSample
        );

        try {

            log.info(
                    "Sending image analysis request to VLM. Filename: {}",
                    safeFilename
            );

            // Send the multipart request to FastAPI.
            Map<String, Object> response = restClient

                    .post()

                    .uri(INFERENCE_ENDPOINT)

                    .contentType(MediaType.MULTIPART_FORM_DATA)

                    .body(bodyBuilder.build())

                    .retrieve()

                    .body(
                            new ParameterizedTypeReference<
                                    Map<String, Object>
                                    >() {
                            }
                    );

            // Verify that FastAPI returned a response.
            if (response == null) {

                throw new VlmClientException(
                        "VLM service returned an empty response."
                );
            }

            // Extract the generated answer.
            Object answerValue = response.get("answer");

            // Extract inference duration.
            Object durationValue =
                    response.get("generation_time_seconds");

            if (!(answerValue instanceof String answer)
                    || answer.isBlank()) {

                throw new VlmClientException(
                        "VLM service returned an invalid answer."
                );
            }

            if (!(durationValue instanceof Number duration)) {

                throw new VlmClientException(
                        "VLM service returned an invalid generation duration."
                );
            }

            VlmInferenceResponse result =
                    new VlmInferenceResponse(
                            answer,
                            duration.doubleValue()
                    );

            log.info(
                    "VLM analysis completed. Generation time: {} seconds.",
                    result.generationTimeSeconds()
            );

            return result;

        } catch (VlmClientException exception) {

            // Preserve validation and response errors.
            throw exception;

        } catch (RestClientResponseException exception) {

            /*
             * FastAPI returns structured validation details for HTTP 422.
             *
             * Log the response body temporarily so we can identify
             * which multipart field or value was rejected.
             */
            String responseBody = exception.getResponseBodyAsString();

            // Avoid excessively large diagnostic log entries.
            if (responseBody.length() > 2000) {
                responseBody = responseBody.substring(0, 2000);
            }

            log.error(
                    "VLM service returned HTTP status {}. Response body: {}",
                    exception.getStatusCode().value(),
                    responseBody
            );

            throw new VlmClientException(
                    "VLM service returned an unsuccessful HTTP response.",
                    exception
            );
        }
    }


    // ============================================================
    // REQUEST VALIDATION
    // ============================================================

    /**
     * Validates inference parameters before making an HTTP request.
     */
    private void validateRequest(

            byte[] imageBytes,

            String prompt,

            int maxTokensToGenerate,

            double temperature,

            double topP

    ) {

        if (imageBytes == null || imageBytes.length == 0) {

            throw new IllegalArgumentException(
                    "Image cannot be empty."
            );
        }

        if (imageBytes.length > MAX_IMAGE_SIZE_BYTES) {

            throw new IllegalArgumentException(
                    "Image exceeds the 10 MB upload limit."
            );
        }

        if (!StringUtils.hasText(prompt)) {

            throw new IllegalArgumentException(
                    "Prompt cannot be empty."
            );
        }

        if (prompt.length() > 2000) {

            throw new IllegalArgumentException(
                    "Prompt cannot exceed 2000 characters."
            );
        }

        if (maxTokensToGenerate < 1
                || maxTokensToGenerate > 256) {

            throw new IllegalArgumentException(
                    "Maximum generated tokens must be between 1 and 256."
            );
        }

        if (!Double.isFinite(temperature)
                || temperature <= 0
                || temperature > 2) {

            throw new IllegalArgumentException(
                    "Temperature must be greater than 0 and at most 2."
            );
        }

        if (!Double.isFinite(topP)
                || topP <= 0
                || topP > 1) {

            throw new IllegalArgumentException(
                    "Top-p must be greater than 0 and at most 1."
            );
        }
    }


    // ============================================================
    // CONTENT TYPE
    // ============================================================

    /**
     * Resolves the MIME type stored in StoreApp metadata.
     *
     * If metadata is missing or invalid, use
     * application/octet-stream.
     *
     * FastAPI/Pillow will still validate the actual image contents.
     */
    private MediaType resolveContentType(String contentType) {

        if (!StringUtils.hasText(contentType)) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }

        try {

            return MediaType.parseMediaType(contentType);

        } catch (IllegalArgumentException exception) {

            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}