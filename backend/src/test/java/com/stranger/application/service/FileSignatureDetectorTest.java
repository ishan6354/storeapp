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

        assertTrue(isImage(createMinimalBmp()));
    }

    @Test
    void shouldDetectLittleEndianTiff() throws Exception {

        byte[] header = createClassicTiffHeaderLittleEndian();

        assertTrue(isImage(header));
        assertEquals("image/tiff", detectContentType(header));
    }

    @Test
    void shouldDetectBigEndianTiff() throws Exception {

        byte[] header = createClassicTiffHeaderBigEndian();

        assertTrue(isImage(header));
        assertEquals("image/tiff", detectContentType(header));
    }
    @Test
    void shouldNotDetectTruncatedLittleEndianTiff() throws Exception {

        assertFalse(isImage(new byte[]{
                0x49, 0x49, 0x2A, 0x00
        }));
    }

    @Test
    void shouldNotDetectTruncatedBigEndianTiff() throws Exception {

        assertFalse(isImage(new byte[]{
                0x4D, 0x4D, 0x00, 0x2A
        }));
    }

    @Test
    void shouldNotDetectTiffWithZeroIfdOffset() throws Exception {

        byte[] header = createClassicTiffHeaderLittleEndian();

        for (int i = 4; i < 8; i++) {
            header[i] = 0;
        }

        assertFalse(isImage(header));
    }

    @Test
    void shouldNotDetectTiffWithIfdOffsetBeforeHeader() throws Exception {

        byte[] header = createClassicTiffHeaderLittleEndian();

        header[4] = 4;

        assertFalse(isImage(header));
    }

    @Test
    void shouldNotDetectTiffWithUnalignedIfdOffset() throws Exception {

        byte[] header = createClassicTiffHeaderLittleEndian();

        header[4] = 9;

        assertFalse(isImage(header));
    }
    @Test
    void shouldDetectBigTiffLittleEndian() throws Exception {

        assertTrue(isImage(createBigTiffHeaderLittleEndian()));
    }

    @Test
    void shouldDetectBigTiffBigEndian() throws Exception {

        assertTrue(isImage(createBigTiffHeaderBigEndian()));
    }

    @Test
    void shouldNotDetectTruncatedBigTiffHeader() throws Exception {

        assertFalse(isImage(new byte[]{
                0x49, 0x49, 0x2B, 0x00
        }));
    }

    @Test
    void shouldNotDetectBigTiffWithInvalidOffsetSize() throws Exception {

        byte[] header = createBigTiffHeaderLittleEndian();

        header[4] = 4;

        assertFalse(isImage(header));
    }

    @Test
    void shouldNotDetectBigTiffWithNonZeroReservedField() throws Exception {

        byte[] header = createBigTiffHeaderLittleEndian();

        header[6] = 1;

        assertFalse(isImage(header));
    }

    @Test
    void shouldNotDetectBigTiffWithInvalidIfdOffset() throws Exception {

        byte[] header = createBigTiffHeaderLittleEndian();

        header[8] = 8;

        assertFalse(isImage(header));
    }
    private static byte[] createClassicTiffHeaderLittleEndian() {

        byte[] header = new byte[8];

        header[0] = 0x49;
        header[1] = 0x49;
        header[2] = 0x2A;
        header[3] = 0x00;

        // First IFD offset = 8.
        header[4] = 8;

        return header;
    }

    private static byte[] createClassicTiffHeaderBigEndian() {

        byte[] header = new byte[8];

        header[0] = 0x4D;
        header[1] = 0x4D;
        header[2] = 0x00;
        header[3] = 0x2A;

        // First IFD offset = 8.
        header[7] = 8;

        return header;
    }

    private static byte[] createBigTiffHeaderLittleEndian() {

        byte[] header = new byte[16];

        header[0] = 0x49;
        header[1] = 0x49;
        header[2] = 0x2B;
        header[3] = 0x00;

        // Offset size = 8.
        header[4] = 8;

        // Reserved bytes remain zero.

        // First IFD offset = 16.
        header[8] = 16;

        return header;
    }

    private static byte[] createBigTiffHeaderBigEndian() {

        byte[] header = new byte[16];

        header[0] = 0x4D;
        header[1] = 0x4D;
        header[2] = 0x00;
        header[3] = 0x2B;

        // Offset size = 8.
        header[5] = 8;

        // Reserved bytes remain zero.

        // First IFD offset = 16.
        header[15] = 16;

        return header;
    }

    @Test
    void shouldDetectIco() throws Exception {

        byte[] ico = createMinimalIco();

        assertTrue(isImage(ico));

        assertEquals("image/x-icon", detectContentType(ico));
    }
    @Test
    void shouldNotDetectTruncatedIcoHeader() throws Exception {

        assertFalse(isImage(new byte[]{
                0x00, 0x00, 0x01, 0x00
        }));
    }

    @Test
    void shouldNotDetectIcoWithZeroImages() throws Exception {

        byte[] ico = createMinimalIco();
        ico[4] = 0;
        ico[5] = 0;

        assertFalse(isImage(ico));
    }

    @Test
    void shouldNotDetectIcoWithNonZeroReservedField() throws Exception {

        byte[] ico = createMinimalIco();
        ico[0] = 1;

        assertFalse(isImage(ico));
    }

    @Test
    void shouldNotDetectIcoWithNonZeroEntryReservedField() throws Exception {

        byte[] ico = createMinimalIco();
        ico[9] = 1;

        assertFalse(isImage(ico));
    }

    @Test
    void shouldNotDetectIcoWithTruncatedDirectoryEntries() throws Exception {

        byte[] ico = createMinimalIco();

        // Declare two entries but provide only one.
        ico[4] = 2;

        byte[] truncated = java.util.Arrays.copyOf(ico, 22);

        assertFalse(isImage(truncated));
    }

    @Test
    void shouldNotDetectIcoWithInvalidImageOffset() throws Exception {

        byte[] ico = createMinimalIco();

        // Image data cannot overlap the directory.
        ico[18] = 21;

        assertFalse(isImage(ico));
    }

    @Test
    void shouldNotDetectIcoWithZeroImageResourceSize() throws Exception {

        byte[] ico = createMinimalIco();

        for (int i = 14; i <= 17; i++) {
            ico[i] = 0;
        }

        assertFalse(isImage(ico));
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

    @Test
    void shouldNotDetectTextStartingWithBmAsImage() throws Exception {

        byte[] csv = "BMI,account,total\r\n"
                .getBytes(StandardCharsets.US_ASCII);

        assertFalse(isImage(csv));

        String detected = detectContentType(csv);

        assertNull(detected);

        assertEquals(
                "text/csv",
                FileSignatureDetector.resolveContentType(
                        detected,
                        "text/csv"
                )
        );
    }

    @Test
    void shouldNotDetectTruncatedBmpHeader() throws Exception {

        assertFalse(isImage(
                "BM".getBytes(StandardCharsets.US_ASCII)
        ));
    }

    @Test
    void shouldNotDetectBmpWithNonZeroReservedFields() throws Exception {

        byte[] bmp = createMinimalBmp();

        bmp[6] = 1;

        assertFalse(isImage(bmp));
    }

    @Test
    void shouldNotDetectBmpWithInvalidDibHeaderSize() throws Exception {

        byte[] bmp = createMinimalBmp();

        bmp[14] = 3;

        assertFalse(isImage(bmp));
    }

    @Test
    void shouldNotDetectBmpWithInvalidPixelOffset() throws Exception {

        byte[] bmp = createMinimalBmp();

        bmp[10] = 20;

        assertFalse(isImage(bmp));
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

    private static byte[] createMinimalBmp() {

        // 14-byte BMP file header.
        // 40-byte BITMAPINFOHEADER.
        // 4-byte pixel row for a 1x1, 24-bit image.
        byte[] bmp = new byte[58];

        bmp[0] = (byte) 'B';
        bmp[1] = (byte) 'M';

        // Total file size: 58 bytes.
        bmp[2] = 58;

        // Pixel data begins at byte 54.
        bmp[10] = 54;

        // DIB header size: 40 bytes.
        bmp[14] = 40;

        // Width: 1 pixel.
        bmp[18] = 1;

        // Height: 1 pixel.
        bmp[22] = 1;

        // Color planes: 1.
        bmp[26] = 1;

        // Bits per pixel: 24.
        bmp[28] = 24;

        // Image data size: 4 bytes.
        bmp[34] = 4;

        return bmp;
    }

    private String detectContentType(byte[] content) throws Exception {

        try (InputStream input = new ByteArrayInputStream(content)) {

            return FileSignatureDetector.detectContentType(input);
        }
    }
    private static byte[] createMinimalIco() {

        // 6-byte ICONDIR.
        // 16-byte directory entry.
        // 40-byte BITMAPINFOHEADER.
        // 4-byte XOR bitmap row.
        // 4-byte AND mask row.
        byte[] ico = new byte[70];

        // ICONDIR
        // Reserved = 0.
        // Type = 1 (icon).
        // Image count = 1.
        ico[2] = 1;
        ico[4] = 1;

        // ICONDIRENTRY
        ico[6] = 1;    // Width.
        ico[7] = 1;    // Height.
        ico[8] = 0;    // Color count.
        ico[9] = 0;    // Reserved.

        ico[10] = 1;   // Planes.
        ico[12] = 32;  // Bits per pixel.

        // Image resource size = 48 bytes.
        ico[14] = 48;

        // Image resource offset = 22 bytes.
        ico[18] = 22;

        // BITMAPINFOHEADER
        ico[22] = 40;  // Header size.
        ico[26] = 1;   // Width.
        ico[30] = 2;   // Height including XOR and AND masks.
        ico[34] = 1;   // Planes.
        ico[36] = 32;  // Bits per pixel.
        ico[42] = 8;   // Image data size.

        return ico;
    }
}