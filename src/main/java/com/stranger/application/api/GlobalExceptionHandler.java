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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

// Spring MVC exception handling.
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.io.IOException;
import java.time.Instant;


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
    // SHARED ERROR RESPONSE BUILDER
    // ============================================================

    /**
     * Creates the standard API error response.
     *
     * All exception handlers use this method so that every error
     * follows the same response structure.
     *
     * Centralizing response creation prevents duplication and makes
     * future changes to ApiErrorResponse easier.
     *
     * @param status HTTP status to return
     * @param message explanation intended for the API client
     * @param request original HTTP request
     * @return standardized HTTP error response
     */
    private ResponseEntity<ApiErrorResponse> buildResponse(
            HttpStatus status,
            String message,
            HttpServletRequest request
    ) {

        // Capture the time at which the error response is generated.
        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),

                // Numeric HTTP status, for example 404 or 500.
                status.value(),

                // Standard HTTP description, for example NOT_FOUND.
                status.getReasonPhrase(),

                // Error message intended for the client.
                message,

                // Request path where the error occurred.
                request.getRequestURI()
        );


        // Return the response with its matching HTTP status code.
        return ResponseEntity
                .status(status)
                .body(response);
    }

}