package com.stranger.application.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class FileSignatureDetectorTest {

    @Test
    void shouldDetectJpeg() throws Exception {

        byte[] header = {
                (byte) 0xFF, (byte) 0xD8, (byte) 0xFF,
                (byte) 0xE0
        };

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectPng() throws Exception {

        byte[] header = {
                (byte) 0x89, 0x50, 0x4E, 0x47,
                0x0D, 0x0A, 0x1A, 0x0A
        };

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectGif() throws Exception {

        assertTrue(isImage(
                "GIF89a".getBytes(StandardCharsets.US_ASCII)
        ));
    }

    @Test
    void shouldDetectWebP() throws Exception {

        byte[] header = new byte[12];

        System.arraycopy(
                "RIFF".getBytes(StandardCharsets.US_ASCII),
                0,
                header,
                0,
                4
        );

        System.arraycopy(
                "WEBP".getBytes(StandardCharsets.US_ASCII),
                0,
                header,
                8,
                4
        );

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectBmp() throws Exception {

        assertTrue(isImage(
                "BM".getBytes(StandardCharsets.US_ASCII)
        ));
    }

    @Test
    void shouldDetectTiff() throws Exception {

        byte[] header = {
                0x49, 0x49, 0x2A, 0x00
        };

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectIco() throws Exception {

        byte[] header = {
                0x00, 0x00, 0x01, 0x00
        };

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectAvif() throws Exception {

        byte[] header = new byte[24];

        System.arraycopy(
                "ftyp".getBytes(StandardCharsets.US_ASCII),
                0,
                header,
                4,
                4
        );

        System.arraycopy(
                "avif".getBytes(StandardCharsets.US_ASCII),
                0,
                header,
                8,
                4
        );

        assertTrue(isImage(header));
    }

    @Test
    void shouldDetectSvg() throws Exception {

        String svg = """
                <?xml version="1.0" encoding="UTF-8"?>
                <svg xmlns="http://www.w3.org/2000/svg"></svg>
                """;

        assertTrue(isImage(
                svg.getBytes(StandardCharsets.UTF_8)
        ));
    }

    @Test
    void shouldDetectSvgWithLeadingComment() throws Exception {

        String svg = """
                <!-- generated image -->
                <svg xmlns="http://www.w3.org/2000/svg"></svg>
                """;

        assertTrue(isImage(
                svg.getBytes(StandardCharsets.UTF_8)
        ));
    }

    @Test
    void shouldNotDetectPdfAsImage() throws Exception {

        byte[] pdf = "%PDF-1.7"
                .getBytes(StandardCharsets.US_ASCII);

        assertFalse(isImage(pdf));
    }

    @Test
    void shouldNotDetectOrdinaryTextAsImage() throws Exception {

        byte[] text = "Hello StoreApp"
                .getBytes(StandardCharsets.UTF_8);

        assertFalse(isImage(text));
    }

    @Test
    void shouldRejectNullInputStream() {

        assertThrows(
                IllegalArgumentException.class,
                () -> FileSignatureDetector.isImage(null)
        );
    }

    @Test
    void shouldNotCloseProvidedInputStream() throws Exception {

        TrackingInputStream input = new TrackingInputStream(
                new byte[] {
                        (byte) 0xFF,
                        (byte) 0xD8,
                        (byte) 0xFF
                }
        );

        FileSignatureDetector.isImage(input);

        assertFalse(input.closed);
    }

    private boolean isImage(byte[] content) throws Exception {

        try (InputStream input = new ByteArrayInputStream(content)) {
            return FileSignatureDetector.isImage(input);
        }
    }

    private static class TrackingInputStream
            extends ByteArrayInputStream {

        private boolean closed;

        private TrackingInputStream(byte[] content) {
            super(content);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}