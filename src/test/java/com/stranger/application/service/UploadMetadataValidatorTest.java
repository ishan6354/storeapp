package com.stranger.application.service;

import com.stranger.application.exception.InvalidUploadException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UploadMetadataValidatorTest {

    @Test
    void shouldAcceptFilenameWith255UnicodeCharacters() {

        String filename = "😀".repeat(255);

        assertEquals(510, filename.length());

        assertDoesNotThrow(
                () -> UploadMetadataValidator.validateFilename(filename)
        );
    }

    @Test
    void shouldRejectFilenameWith256UnicodeCharacters() {

        String filename = "😀".repeat(256);

        assertThrows(
                InvalidUploadException.class,
                () -> UploadMetadataValidator.validateFilename(filename)
        );
    }

    @Test
    void shouldAcceptContentTypeWith255Characters() {

        assertDoesNotThrow(
                () -> UploadMetadataValidator.validateContentType("x".repeat(255))
        );
    }

    @Test
    void shouldRejectContentTypeWith256Characters() {

        assertThrows(
                InvalidUploadException.class,
                () -> UploadMetadataValidator.validateContentType("x".repeat(256))
        );
    }

    @Test
    void shouldAllowNullContentType() {

        assertDoesNotThrow(
                () -> UploadMetadataValidator.validateContentType(null)
        );
    }
}