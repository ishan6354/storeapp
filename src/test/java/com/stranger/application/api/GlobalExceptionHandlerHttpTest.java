package com.stranger.application.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;


/**
 * Tests the actual HTTP exception-handling behaviour of StoreApp.
 *
 * These tests send HTTP requests through Spring MVC rather than
 * directly calling GlobalExceptionHandler methods.
 *
 * This verifies that Spring correctly identifies exceptions
 * and invokes the corresponding @ExceptionHandler methods.
 */
class GlobalExceptionHandlerHttpTest {

    private MockMvc mockMvc;

    private LocalValidatorFactoryBean validator;


    /**
     * Initialize an isolated Spring MVC environment before each test.
     *
     * We register:
     *
     * 1. A small test-only controller.
     * 2. StoreApp's actual GlobalExceptionHandler.
     * 3. A validator for @Valid request bodies.
     *
     * We deliberately avoid loading the entire application context
     * because these tests focus exclusively on exception handling.
     */
    @BeforeEach
    void setUp() {

        // Initialize Jakarta Bean Validation.
        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        // Build an isolated MVC environment using the actual exception handler.
        mockMvc = standaloneSetup(new ExceptionTestController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }


    // ============================================================
    // 1. MALFORMED JSON
    // ============================================================

    /**
     * Invalid JSON must produce HTTP 400, not HTTP 500.
     */
    @Test
    void shouldReturn400ForMalformedJson() throws Exception {

        mockMvc.perform(
                        post("/__test/errors/body")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{ invalid json")
                )
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/body"));
    }


    // ============================================================
    // 2. VALIDATION FAILURE
    // ============================================================

    /**
     * A request violating @NotBlank must produce HTTP 400.
     *
     * The response should contain the actual validation message.
     */
    @Test
    void shouldReturn400ForValidationFailure() throws Exception {

        mockMvc.perform(
                        post("/__test/errors/validation")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"value\":\"\"}")
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message")
                        .value(containsString("Value is required")));
    }


    // ============================================================
    // 3. UNSUPPORTED HTTP METHOD
    // ============================================================

    /**
     * Sending POST to a GET-only endpoint must produce HTTP 405.
     */
    @Test
    void shouldReturn405ForUnsupportedHttpMethod() throws Exception {

        mockMvc.perform(
                        post("/__test/errors/method")
                )
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/method"));
    }


    // ============================================================
    // 4. UNSUPPORTED CONTENT TYPE
    // ============================================================

    /**
     * An endpoint accepting JSON must reject text/plain requests.
     */
    @Test
    void shouldReturn415ForUnsupportedContentType() throws Exception {

        mockMvc.perform(
                        post("/__test/errors/media")
                                .contentType(MediaType.TEXT_PLAIN)
                                .content("plain text")
                )
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.status").value(415))
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/media"));
    }


    // ============================================================
    // 5. MISSING REQUEST PARAMETER
    // ============================================================

    /**
     * Omitting a required query parameter must produce HTTP 400.
     */
    @Test
    void shouldReturn400ForMissingRequestParameter() throws Exception {

        mockMvc.perform(
                        get("/__test/errors/parameter")
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message")
                        .value(containsString("required")));
    }


    // ============================================================
    // 6. UNEXPECTED APPLICATION EXCEPTION
    // ============================================================

    /**
     * Unexpected application exceptions must still produce HTTP 500.
     *
     * This ensures that adding specific framework exception handlers
     * has not broken the existing generic exception fallback.
     */
    @Test
    void shouldReturn500ForUnexpectedException() throws Exception {

        mockMvc.perform(
                        get("/__test/errors/unexpected")
                )
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.message")
                        .value("An unexpected server error occurred."));
    }


    // ============================================================
    // 7. PRESERVE HTTP 401 UNAUTHORIZED
    // ============================================================

    /**
     * Incorrect login credentials must preserve HTTP 401.
     *
     * ResponseStatusException must not be converted into HTTP 500
     * by the generic exception handler.
     */
    @Test
    void shouldPreserve401FromResponseStatusException() throws Exception {

        mockMvc.perform(
                        get("/__test/errors/status/unauthorized")
                )
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.message")
                        .value("Invalid email or password"))
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/status/unauthorized"));
    }


    // ============================================================
    // 8. PRESERVE HTTP 409 CONFLICT
    // ============================================================

    /**
     * Duplicate registration email must preserve HTTP 409.
     */
    @Test
    void shouldPreserve409FromResponseStatusException() throws Exception {

        mockMvc.perform(
                        get("/__test/errors/status/conflict")
                )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.message")
                        .value("Email address is already registered"))
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/status/conflict"));
    }


    // ============================================================
    // 9. PRESERVE HTTP 400 BAD REQUEST
    // ============================================================

    /**
     * Invalid registration password must preserve HTTP 400.
     */
    @Test
    void shouldPreserve400FromResponseStatusException() throws Exception {

        mockMvc.perform(
                        get("/__test/errors/status/bad-request")
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message")
                        .value("Password cannot exceed 72 UTF-8 bytes"))
                .andExpect(jsonPath("$.path")
                        .value("/__test/errors/status/bad-request"));
    }


    // ============================================================
    // TEST-ONLY CONTROLLER
    // ============================================================

    /**
     * Provides simple endpoints that deliberately trigger
     * different Spring MVC exceptions.
     *
     * This controller exists only inside the test class.
     * It is not included in the production application.
     */
    @RestController
    @RequestMapping("/__test/errors")
    static class ExceptionTestController {


        /**
         * Endpoint used to test malformed JSON handling.
         */
        @PostMapping(
                value = "/body",
                consumes = MediaType.APPLICATION_JSON_VALUE
        )
        String receiveBody(@RequestBody TestRequest request) {

            return "Received: " + request.value();
        }


        /**
         * Endpoint used to test Jakarta Bean Validation.
         */
        @PostMapping(
                value = "/validation",
                consumes = MediaType.APPLICATION_JSON_VALUE
        )
        String validateBody(@Valid @RequestBody TestRequest request) {

            return "Received: " + request.value();
        }


        /**
         * GET-only endpoint used to test HTTP 405 handling.
         */
        @GetMapping("/method")
        String getOnly() {

            return "GET request accepted";
        }


        /**
         * JSON-only endpoint used to test HTTP 415 handling.
         */
        @PostMapping(
                value = "/media",
                consumes = MediaType.APPLICATION_JSON_VALUE
        )
        String jsonOnly(@RequestBody String body) {

            return "Received JSON";
        }


        /**
         * Endpoint requiring a query parameter.
         */
        @GetMapping("/parameter")
        String requiredParameter(
                @RequestParam("required") String required
        ) {

            return required;
        }


        /**
         * Deliberately throws an unexpected exception.
         *
         * This verifies the existing generic HTTP 500 handler.
         */
        @GetMapping("/unexpected")
        String unexpected() {

            throw new IllegalStateException(
                    "Internal test exception"
            );
        }


        /**
         * Simulates an incorrect login.
         */
        @GetMapping("/status/unauthorized")
        String unauthorized() {

            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid email or password"
            );
        }


        /**
         * Simulates registration using an existing email.
         */
        @GetMapping("/status/conflict")
        String conflict() {

            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Email address is already registered"
            );
        }


        /**
         * Simulates an invalid registration password.
         */
        @GetMapping("/status/bad-request")
        String badRequest() {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Password cannot exceed 72 UTF-8 bytes"
            );
        }
    }


    // ============================================================
    // TEST REQUEST DTO
    // ============================================================

    /**
     * Small request DTO used to test request-body validation.
     */
    record TestRequest(

            @NotBlank(message = "Value is required")
            String value

    ) {
    }
}