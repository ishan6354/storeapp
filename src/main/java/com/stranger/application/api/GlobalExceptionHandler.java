package com.stranger.application.api;

import com.stranger.application.api.dto.response.ApiErrorResponse;
import com.stranger.application.exception.*;
import jakarta.servlet.http.HttpServletRequest;

import org.hibernate.ObjectNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.io.IOException;
import java.time.Instant;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log =
            LoggerFactory.getLogger(GlobalExceptionHandler.class);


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

    @ExceptionHandler(ObjectDeletedOnStorageNodeException.class)
    public ResponseEntity<ApiErrorResponse> handleObjectDeletedOnStorageNode(
            ObjectDeletedOnStorageNodeException exception,
            HttpServletRequest request
    ) {

        HttpStatus status = HttpStatus.BAD_GATEWAY;

        return ResponseEntity.status(status).body(
                new ApiErrorResponse(
                        Instant.now(),
                        status.value(),
                        status.getReasonPhrase(),
                        exception.getMessage(),
                        request.getRequestURI()
                )
        );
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

    @ExceptionHandler(ObjectIntegrityException.class)
    public ResponseEntity<ApiErrorResponse> handleIntegrityFailure(
            ObjectIntegrityException exception,
            HttpServletRequest request
    ) {

        log.error("Object integrity verification failed", exception);

        return buildResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Stored object failed integrity verification.",
                request
        );
    }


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

    @ExceptionHandler(InsufficientHealthyNodesException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientHealthyNodes(
            InsufficientHealthyNodesException exception,
            HttpServletRequest request
    ) {

        HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI()
        );

        return ResponseEntity.status(status).body(response);
    }

    @ExceptionHandler(ChunkMissingOnNodeException.class)
    public ResponseEntity<ApiErrorResponse> handleChunkMissingOnNode(
            ChunkMissingOnNodeException exception,
            HttpServletRequest request
    ) {
        HttpStatus status = HttpStatus.BAD_GATEWAY;

        return ResponseEntity.status(status).body(
                new ApiErrorResponse(
                        Instant.now(),
                        status.value(),
                        status.getReasonPhrase(),
                        exception.getMessage(),
                        request.getRequestURI()
                )
        );
    }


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
    @ExceptionHandler(InsufficientReplicasException.class)
    public ResponseEntity<ApiErrorResponse> handleInsufficientReplicas(
            InsufficientReplicasException exception,
            HttpServletRequest request
    ) {

        HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI()
        );

        return ResponseEntity.status(status).body(response);
    }

    @ExceptionHandler(ObjectUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleObjectUnavailable(
            ObjectUnavailableException exception,
            HttpServletRequest request
    ) {

        HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                exception.getMessage(),
                request.getRequestURI()
        );

        return ResponseEntity.status(status).body(response);
    }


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


    private ResponseEntity<ApiErrorResponse> buildResponse(
            HttpStatus status,
            String message,
            HttpServletRequest request
    ) {

        ApiErrorResponse response = new ApiErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                message,
                request.getRequestURI()
        );

        return ResponseEntity
                .status(status)
                .body(response);
    }
}