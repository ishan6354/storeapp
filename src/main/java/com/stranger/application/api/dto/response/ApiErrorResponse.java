package com.stranger.application.api.dto.response;

import java.time.Instant;


/**
 * Represents the standard error response returned by StoreApp's REST API.
 *
 * WHY THIS CLASS EXISTS
 *
 * Different operations can fail for different reasons.
 *
 * Examples:
 *
 * - An object does not exist.
 * - An upload request contains invalid information.
 * - A storage node is unavailable.
 * - A requested chunk cannot be retrieved.
 * - A storage operation fails.
 *
 * Instead of returning a different JSON structure for every error,
 * StoreApp uses this record to maintain one consistent response format.
 *
 *
 * EXAMPLE RESPONSE
 *
 * {
 *   "timestamp": "2026-12-21T12:30:00Z",
 *   "status": 404,
 *   "error": "Not Found",
 *   "message": "Object not found.",
 *   "path": "/api/objects/123"
 * }
 *
 *
 * COMPONENTS
 *
 * timestamp:
 * When the coordinator generated the error response.
 *
 * status:
 * Numeric HTTP status code, such as 400, 404 or 500.
 *
 * error:
 * Standard HTTP status description, such as NOT_FOUND
 * or INTERNAL_SERVER_ERROR.
 *
 * message:
 * Human-readable explanation of the failure.
 *
 * path:
 * Request endpoint where the failure occurred.
 *
 *
 * HOW IT IS USED
 *
 * GlobalExceptionHandler constructs this record whenever it
 * converts an application exception into an HTTP response.
 *
 * Spring's JSON serializer converts the record into a JSON object
 * that can be returned to the API client.
 *
 *
 * WHY THIS IS A RECORD
 *
 * This class only carries response data.
 *
 * It does not need to implement business operations or manage
 * mutable state.
 *
 * Java records automatically generate:
 *
 * - A constructor.
 * - An accessor for every component.
 * - equals().
 * - hashCode().
 * - toString().
 *
 * @param timestamp time when the error response was generated
 * @param status numeric HTTP status code
 * @param error standard HTTP status description
 * @param message explanation of the error
 * @param path request endpoint where the error occurred
 */
public record ApiErrorResponse(

        // Time at which GlobalExceptionHandler created this response.
        Instant timestamp,

        // Numeric HTTP status, for example 400, 404 or 500.
        int status,

        // Standard HTTP description, for example NOT_FOUND.
        String error,

        // Human-readable explanation of what went wrong.
        String message,

        // API endpoint where the request failed.
        String path

) {
}