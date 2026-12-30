package com.stranger.application.api;

// Standard response structure returned when an API request fails.
import com.stranger.application.api.dto.response.ApiErrorResponse;

// Application-specific exceptions.
import com.stranger.application.exception.*;

// Provides information about the incoming HTTP request.
import jakarta.servlet.http.HttpServletRequest;

// Logging.
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// HTTP status codes and response objects.
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

// Spring MVC exception handling.
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.time.Instant;
import java.util.stream.Collectors;


/**
 * Centralized exception handling for StoreApp's REST API.
 *
 * WHY THIS CLASS EXISTS
 *
 * Different services throw different exceptions when something
 * goes wrong.
 *
 * Examples:
 *
 * - An object does not exist.
 * - An upload request is invalid.
 * - A storage node is unavailable.
 * - A replica cannot be retrieved.
 * - A storage operation fails.
 *
 * Without centralized exception handling, individual controllers
 * would need to convert every exception into an HTTP response.
 *
 * This class handles that responsibility in one place.
 *
 *
 * HOW SPRING USES THIS CLASS
 *
 * @RestControllerAdvice tells Spring that this class contains
 * exception handlers that apply across REST controllers.
 *
 * Each @ExceptionHandler method specifies which exception it handles.
 *
 * When an exception occurs during a controller request, Spring
 * searches for a matching handler and invokes it automatically.
 *
 *
 * ERROR RESPONSE FORMAT
 *
 * Every handler returns ApiErrorResponse.
 *
 * The response contains:
 *
 * - Timestamp.
 * - HTTP status code.
 * - HTTP status description.
 * - Error message.
 * - Request path.
 *
 *
 * SECURITY
 *
 * Internal exceptions should not automatically expose stack traces,
 * database details or infrastructure information to API clients.
 *
 * Unexpected errors and storage I/O failures are logged internally
 * and returned with generic messages.
 *
 * Individual business exceptions return their messages where
 * the application deliberately exposes those messages.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log =
            LoggerFactory.getLogger(GlobalExceptionHandler.class);


    // ============================================================
    // OBJECT NOT FOUND
    // ============================================================

    /**
     * Handles requests referring to an object that does not exist.
     *
     * HTTP 404 NOT FOUND
     *
     * Example:
     *
     * GET /api/objects/{nonexistent-id}
     *
     * Important:
     * This handles StoreApp's custom ObjectNotFoundException,
     * not Hibernate's similarly named exception.
     */
    @ExceptionHandler(ObjectNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleObjectNotFound(
            ObjectNotFoundException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_FOUND,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // STORAGE NODE REPORTED THAT AN OBJECT WAS DELETED
    // ============================================================

    /**
     * Handles an object-deletion response received from a storage node.
     *
     * HTTP 502 BAD GATEWAY
     *
     * This means the coordinator received an unsuccessful response
     * from one of its downstream storage services.
     */
    @ExceptionHandler(ObjectDeletedOnStorageNodeException.class)
    public ResponseEntity<ApiErrorResponse> handleObjectDeletedOnStorageNode(
            ObjectDeletedOnStorageNodeException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_GATEWAY,
                exception.getMessage(),
                request
        );
    }

    // ============================================================
// SPRING RESPONSE STATUS EXCEPTION
// ============================================================

    /**
     * Preserves HTTP statuses explicitly raised by application code.
     *
     * Examples:
     *
     * Incorrect login:
     * HTTP 401 UNAUTHORIZED
     *
     * Duplicate registration:
     * HTTP 409 CONFLICT
     *
     * Invalid registration password:
     * HTTP 400 BAD REQUEST
     *
     * Without this handler, ResponseStatusException could be caught
     * by the generic Exception handler and incorrectly converted to 500.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiErrorResponse> handleResponseStatusException(
            ResponseStatusException exception,
            HttpServletRequest request
    ) {

        // Preserve the original HTTP status selected by the application.
        HttpStatusCode status = exception.getStatusCode();

        // Preserve the original reason intended for the client.
        String message = exception.getReason();

        // Provide a fallback when no reason was supplied.
        if (message == null || message.isBlank()) {

            message = status instanceof HttpStatus httpStatus
                    ? httpStatus.getReasonPhrase()
                    : "Request failed.";
        }

        return buildResponse(
                status,
                message,
                request
        );
    }


    // ============================================================
    // INVALID UPLOAD
    // ============================================================

    /**
     * Handles upload requests that violate upload-specific rules.
     *
     * HTTP 400 BAD REQUEST
     *
     * Examples include invalid upload information or invalid
     * upload parameters.
     */
    // ============================================================
    // AUTHENTICATION RATE LIMIT EXCEEDED
    // ============================================================

    /**
     * Handles excessive login or registration requests.
     *
     * HTTP 429 TOO MANY REQUESTS
     *
     * Retry-After tells the client how many seconds to wait
     * before retrying.
     */
    @ExceptionHandler(AuthenticationRateLimitExceededException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthenticationRateLimitExceeded(
            AuthenticationRateLimitExceededException exception,
            HttpServletRequest request
    ) {

        HttpStatus status = HttpStatus.TOO_MANY_REQUESTS;

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI()
        );

        return ResponseEntity
                .status(status)
                .header(
                        HttpHeaders.RETRY_AFTER,
                        Long.toString(exception.getRetryAfterSeconds())
                )
                .body(response);
    }

    @ExceptionHandler(InvalidUploadException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidUpload(
            InvalidUploadException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // INVALID REQUEST
    // ============================================================

    /**
     * Handles requests that contain invalid application-level input.
     *
     * HTTP 400 BAD REQUEST
     */
    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidRequest(
            InvalidRequestException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // OBJECT STATE CONFLICT
    // ============================================================

    /**
     * Handles operations that conflict with the object's current state.
     *
     * HTTP 409 CONFLICT
     *
     * Example:
     *
     * Trying to perform an operation that is not permitted
     * while an object is being deleted.
     */
    @ExceptionHandler(ObjectStateConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleStateConflict(
            ObjectStateConflictException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.CONFLICT,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // OBJECT INTEGRITY FAILURE
    // ============================================================

    /**
     * Handles failures during object integrity verification.
     *
     * HTTP 500 INTERNAL SERVER ERROR
     *
     * The exception is logged with its complete details.
     *
     * However, the client receives a generic message rather than
     * internal integrity-checking details.
     */
    @ExceptionHandler(ObjectIntegrityException.class)
    public ResponseEntity<ApiErrorResponse> handleIntegrityFailure(
            ObjectIntegrityException exception,
            HttpServletRequest request
    ) {

        // Preserve the complete exception for internal investigation.
        log.error(
                "Object integrity verification failed",
                exception
        );


        /*
         * Do not expose internal integrity-checking details
         * to the API client.
         */
        return buildResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Stored object failed integrity verification.",
                request
        );
    }


    // ============================================================
    // MISSING MULTIPART FILE
    // ============================================================

    /**
     * Handles multipart requests where a required file part is missing.
     *
     * HTTP 400 BAD REQUEST
     *
     * Example:
     *
     * Sending an upload request without the required "file" field.
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingPart(
            MissingServletRequestPartException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                "Required file part is missing.",
                request
        );
    }


    // ============================================================
    // UPLOAD SESSION NOT FOUND
    // ============================================================

    /**
     * Handles requests referring to an upload session that does not exist.
     *
     * HTTP 404 NOT FOUND
     */
    @ExceptionHandler(UploadSessionNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleUploadSessionNotFound(
            UploadSessionNotFoundException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_FOUND,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // INSUFFICIENT HEALTHY STORAGE NODES
    // ============================================================

    /**
     * Handles requests where too few healthy storage nodes are available
     * to satisfy the configured replication factor.
     *
     * HTTP 503 SERVICE UNAVAILABLE
     *
     * This is generally a temporary infrastructure condition.
     */
    @ExceptionHandler(InsufficientHealthyNodesException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientHealthyNodes(
            InsufficientHealthyNodesException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // CHUNK MISSING ON A STORAGE NODE
    // ============================================================

    /**
     * Handles a response indicating that a requested chunk
     * does not exist on the selected storage node.
     *
     * HTTP 502 BAD GATEWAY
     *
     * The coordinator received an unsuccessful response from
     * one of its downstream storage nodes.
     */
    @ExceptionHandler(ChunkMissingOnNodeException.class)
    public ResponseEntity<ApiErrorResponse> handleChunkMissingOnNode(
            ChunkMissingOnNodeException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_GATEWAY,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // EXPIRED UPLOAD SESSION
    // ============================================================

    /**
     * Handles upload sessions that have exceeded their allowed lifetime.
     *
     * HTTP 410 GONE
     *
     * Unlike a nonexistent session, an expired session represents
     * a session that existed but is no longer valid.
     */
    @ExceptionHandler(UploadSessionExpiredException.class)
    public ResponseEntity<ApiErrorResponse> handleUploadSessionExpired(
            UploadSessionExpiredException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.GONE,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // INSUFFICIENT REPLICAS
    // ============================================================

    /**
     * Handles situations where the required replicas cannot be
     * maintained or retrieved.
     *
     * HTTP 503 SERVICE UNAVAILABLE
     *
     * The operation cannot safely continue with the currently
     * available replicas.
     */
    @ExceptionHandler(InsufficientReplicasException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientReplicas(
            InsufficientReplicasException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // OBJECT UNAVAILABLE
    // ============================================================

    /**
     * Handles requests for objects that currently cannot be accessed.
     *
     * HTTP 503 SERVICE UNAVAILABLE
     *
     * The object may exist in the database, but StoreApp cannot
     * currently retrieve a usable copy.
     */
    @ExceptionHandler(ObjectUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleObjectUnavailable(
            ObjectUnavailableException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getMessage(),
                request
        );
    }


    // ============================================================
    // INVALID REQUEST PARAMETER
    // ============================================================

    /**
     * Handles parameters that cannot be converted to their expected types.
     *
     * HTTP 400 BAD REQUEST
     *
     * Example:
     *
     * An endpoint expects an integer chunk number, but receives
     * a non-numeric value.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidParameter(
            MethodArgumentTypeMismatchException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                "Invalid value for parameter: " + exception.getName(),
                request
        );
    }


    // ============================================================
    // UPLOAD SIZE LIMIT EXCEEDED
    // ============================================================

    /**
     * Handles uploaded files that exceed the configured size limit.
     *
     * HTTP 413 PAYLOAD TOO LARGE
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiErrorResponse> handleFileTooLarge(
            MaxUploadSizeExceededException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.PAYLOAD_TOO_LARGE,
                "Uploaded file exceeds the maximum allowed size.",
                request
        );
    }


    // ============================================================
    // STORAGE I/O FAILURE
    // ============================================================

    /**
     * Handles filesystem and other storage-related I/O failures.
     *
     * HTTP 500 INTERNAL SERVER ERROR
     *
     * The actual exception is logged for investigation.
     *
     * The client receives a generic message without internal
     * filesystem paths or implementation details.
     */
    @ExceptionHandler(IOException.class)
    public ResponseEntity<ApiErrorResponse> handleStorageError(
            IOException exception,
            HttpServletRequest request
    ) {

        log.error(
                "Storage I/O failure at {}",
                request.getRequestURI(),
                exception
        );

        return buildResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "A storage operation failed.",
                request
        );
    }


    // ============================================================
    // UNEXPECTED APPLICATION FAILURE
    // ============================================================

    /**
     * Fallback handler for exceptions without a more specific handler.
     *
     * HTTP 500 INTERNAL SERVER ERROR
     *
     * This prevents unexpected exceptions from producing inconsistent
     * response formats or exposing their internal details to clients.
     *
     * More specific exception handlers take precedence when Spring
     * finds a matching exception type.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleGeneralError(
            Exception exception,
            HttpServletRequest request
    ) {

        log.error(
                "Unexpected error at {}",
                request.getRequestURI(),
                exception
        );

        return buildResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected server error occurred.",
                request
        );
    }

    // ============================================================
    // SHARED LINK NOT FOUND OR UNAVAILABLE
    // ============================================================

    /**
     * Handles public sharing links that cannot be used.
     *
     * HTTP 404 NOT FOUND
     *
     * The same response is returned for nonexistent, expired
     * and revoked links.
     */
    @ExceptionHandler(SharedLinkNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleSharedLinkNotFound(
            SharedLinkNotFoundException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_FOUND,
                exception.getMessage(),
                request
        );
    }



    // ============================================================
// AI JOB NOT FOUND
// ============================================================

    /**
     * Handles requests referring to a missing or inaccessible AI job.
     *
     * HTTP 404 NOT FOUND
     */
    @ExceptionHandler(AiJobNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleAiJobNotFound(
            AiJobNotFoundException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_FOUND,
                exception.getMessage(),
                request
        );
    }



    // ============================================================
// INVALID REQUEST BODY
// ============================================================

    /**
     * Handles malformed JSON or request bodies that cannot be
     * converted into the expected Java object.
     *
     * HTTP 400 BAD REQUEST
     *
     * Examples:
     *
     * - Invalid JSON syntax.
     * - A request body containing incompatible data types.
     * - A missing or unreadable required request body.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleUnreadableRequestBody(
            HttpMessageNotReadableException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                "Request body is missing or contains invalid data.",
                request
        );
    }


// ============================================================
// REQUEST BODY VALIDATION FAILURE
// ============================================================

    /**
     * Handles validation failures produced by @Valid.
     *
     * HTTP 400 BAD REQUEST
     *
     * Examples:
     *
     * - Missing registration email.
     * - Blank password.
     * - Missing required AI job information.
     *
     * Validation messages are collected from the request DTO.
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidationFailure(
            MethodArgumentNotValidException exception,
            HttpServletRequest request
    ) {

        // Collect meaningful validation messages from the invalid fields.
        String validationMessage = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(error ->
                        error.getField() + ": " + error.getDefaultMessage()
                )
                .distinct()
                .collect(Collectors.joining("; "));

        // Provide a fallback when no field-specific message is available.
        if (validationMessage.isBlank()) {
            validationMessage = "Request validation failed.";
        }

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                validationMessage,
                request
        );
    }


// ============================================================
// UNSUPPORTED HTTP METHOD
// ============================================================

    /**
     * Handles requests using an HTTP method that an endpoint
     * does not support.
     *
     * HTTP 405 METHOD NOT ALLOWED
     *
     * Example:
     *
     * Sending DELETE to an endpoint that only supports GET.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.METHOD_NOT_ALLOWED,
                "The requested HTTP method is not supported for this endpoint.",
                request
        );
    }


// ============================================================
// UNSUPPORTED REQUEST CONTENT TYPE
// ============================================================

    /**
     * Handles requests whose Content-Type is not supported
     * by the target endpoint.
     *
     * HTTP 415 UNSUPPORTED MEDIA TYPE
     *
     * Example:
     *
     * Sending text/plain to an endpoint expecting application/json.
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "The request content type is not supported.",
                request
        );
    }


// ============================================================
// UNSUPPORTED RESPONSE MEDIA TYPE
// ============================================================

    /**
     * Handles requests requesting a response format that
     * the endpoint cannot produce.
     *
     * HTTP 406 NOT ACCEPTABLE
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiErrorResponse> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_ACCEPTABLE,
                "The requested response format is not supported.",
                request
        );
    }


// ============================================================
// MISSING REQUEST PARAMETER
// ============================================================

    /**
     * Handles requests that omit a required query parameter.
     *
     * HTTP 400 BAD REQUEST
     *
     * Example:
     *
     * An endpoint requires ?chunkNumber=1 but the parameter is absent.
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingRequestParameter(
            MissingServletRequestParameterException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.BAD_REQUEST,
                "Required request parameter is missing: "
                        + exception.getParameterName(),
                request
        );
    }


// ============================================================
// RESOURCE NOT FOUND
// ============================================================

    /**
     * Handles requests for resources that do not exist.
     *
     * HTTP 404 NOT FOUND
     *
     * This complements StoreApp's application-specific
     * ObjectNotFoundException handler.
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(
            NoResourceFoundException exception,
            HttpServletRequest request
    ) {

        return buildResponse(
                HttpStatus.NOT_FOUND,
                "The requested resource was not found.",
                request
        );
    }


    // ============================================================
    // SHARED ERROR RESPONSE BUILDER
    // ============================================================

    /**
     * Creates the standard API error response.
     *
     * Accepts HttpStatusCode so that both standard HTTP statuses
     * and custom HTTP status codes can be preserved.
     */
    private ResponseEntity<ApiErrorResponse> buildResponse(
            HttpStatusCode status,
            String message,
            HttpServletRequest request
    ) {

        // Resolve the standard HTTP description when available.
        String error = status instanceof HttpStatus httpStatus
                ? httpStatus.getReasonPhrase()
                : "HTTP " + status.value();

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                error,
                message,
                request.getRequestURI()
        );

        return ResponseEntity
                .status(status)
                .body(response);
    }


}