package com.stranger.application.service;

import com.stranger.application.exception.InvalidUploadException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UploadSizeValidatorTest {

    private static final long MAX_TOTAL_SIZE =
            1024L * 1024 * 1024;

    private static final long MAX_IMAGE_SIZE =
            10L * 1024 * 1024;

    private final UploadSizeValidator validator =
            new UploadSizeValidator(
                    MAX_TOTAL_SIZE,
                    MAX_IMAGE_SIZE
            );


    @Test
    void shouldAcceptImageAtExactly10MiB() {

        assertDoesNotThrow(() ->
                validator.validate(
                        MAX_IMAGE_SIZE,
                        "photo.jpg",
                        "image/jpeg"
                )
        );
    }


    @Test
    void shouldRejectImageAbove10MiB() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validate(
                        MAX_IMAGE_SIZE + 1,
                        "photo.jpg",
                        "image/jpeg"
                )
        );
    }


    @Test
    void shouldApplyImageLimitCaseInsensitively() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validate(
                        MAX_IMAGE_SIZE + 1,
                        "PHOTO.PNG",
                        "application/octet-stream"
                )
        );
    }


    @Test
    void shouldApplyImageLimitUsingMimeType() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validate(
                        MAX_IMAGE_SIZE + 1,
                        "photo",
                        "image/jpeg"
                )
        );
    }


    @Test
    void shouldAllowPdfLargerThan10MiB() {

        assertDoesNotThrow(() ->
                validator.validate(
                        100L * 1024 * 1024,
                        "report.pdf",
                        "application/pdf"
                )
        );
    }


    @Test
    void shouldAllowPdfAt1GiB() {

        assertDoesNotThrow(() ->
                validator.validate(
                        MAX_TOTAL_SIZE,
                        "report.pdf",
                        "application/pdf"
                )
        );
    }


    @Test
    void shouldRejectNonImageAbove1GiB() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validate(
                        MAX_TOTAL_SIZE + 1,
                        "report.pdf",
                        "application/pdf"
                )
        );
    }

    @Test
    void shouldRejectUnknownImageFormatByExtension() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validateDetectedContent(
                        MAX_IMAGE_SIZE + 1,
                        "photo.tga",
                        "application/octet-stream",
                        null
                )
        );
    }

    @Test
    void shouldRejectUnknownImageFormatByDeclaredMimeType() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validateDetectedContent(
                        MAX_IMAGE_SIZE + 1,
                        "upload.bin",
                        "image/unknown",
                        null
                )
        );
    }

    @Test
    void shouldRejectRecognizedImageWithGenericMetadata() {

        assertThrows(
                InvalidUploadException.class,
                () -> validator.validateDetectedContent(
                        MAX_IMAGE_SIZE + 1,
                        "upload.bin",
                        "application/octet-stream",
                        "image/avif"
                )
        );
    }

    @Test
    void shouldAllowRecognizedPdfDespiteImageMetadata() {

        assertDoesNotThrow(() ->
                validator.validateDetectedContent(
                        100L * 1024 * 1024,
                        "photo.jpg",
                        "image/jpeg",
                        "application/pdf"
                )
        );
    }
}