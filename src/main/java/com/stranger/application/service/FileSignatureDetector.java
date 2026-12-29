package com.stranger.application.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Detects file formats using their actual content signatures.
 *
 * Only a small prefix of the input is read.
 * The supplied stream is never closed by this class.
 */
public final class FileSignatureDetector {

    private static final int MAX_HEADER_BYTES = 512;

    private static final Set<Long> BMP_DIB_HEADER_SIZES = Set.of(
            12L,   // BITMAPCOREHEADER
            40L,   // BITMAPINFOHEADER
            52L,   // BITMAPV2INFOHEADER
            56L,   // BITMAPV3INFOHEADER
            64L,   // OS22XBITMAPHEADER
            108L,  // BITMAPV4HEADER
            124L   // BITMAPV5HEADER
    );

    /*
     * These are the image formats confirmed to be supported
     * by the current StoreApp VLM Pillow environment.
     */
    private static final Set<String> VLM_SUPPORTED_IMAGE_TYPES = Set.of(
            "image/jpeg",
            "image/png",
            "image/gif",
            "image/webp",
            "image/bmp",
            "image/tiff",
            "image/x-icon",
            "image/avif"
    );

    private FileSignatureDetector() {
    }

    /**
     * Detects the actual file format using its signature.
     *
     * Returns null when the format is not recognized.
     *
     * The supplied stream remains open.
     */
    public static String detectContentType(InputStream input)
            throws IOException {

        return detectContentType(input, -1L);
    }

    /**
     * Detects the actual content type using the file signature.
     *
     * @param input file input stream
     * @param fileSizeBytes total file size, or -1 when unknown
     *
     * The supplied stream remains open.
     */
    public static String detectContentType(
            InputStream input,
            long fileSizeBytes
    ) throws IOException {

        if (input == null) {
            throw new IllegalArgumentException(
                    "Input stream cannot be null."
            );
        }

        if (fileSizeBytes < -1L) {
            throw new IllegalArgumentException(
                    "File size cannot be negative except when unknown."
            );
        }

        byte[] header = input.readNBytes(MAX_HEADER_BYTES);
        header = readCompleteIcoDirectory(input, header);

        if (isJpeg(header)) {
            return "image/jpeg";
        }

        if (isPng(header)) {
            return "image/png";
        }

        if (isGif(header)) {
            return "image/gif";
        }

        if (isWebP(header)) {
            return "image/webp";
        }

        if (isBmp(header)) {
            return "image/bmp";
        }

        if (isTiff(header, fileSizeBytes)) {
            return "image/tiff";
        }

        if (isIco(header)) {
            return "image/x-icon";
        }

        String isoImageType = detectIsoBmffImage(header);

        if (isoImageType != null) {
            return isoImageType;
        }

        if (isSvg(header)) {
            return "image/svg+xml";
        }

        if (isPdf(header)) {
            return "application/pdf";
        }

        return null;
    }

    /**
     * Checks whether a detected MIME type represents an image.
     */
    public static boolean isImageContentType(String contentType) {

        return contentType != null
                && contentType.trim()
                .toLowerCase(Locale.ROOT)
                .startsWith("image/");
    }

    /**
     * Checks whether the detected image format can be passed
     * to the current VLM Pillow environment.
     */
    public static boolean isVlmSupportedImage(String contentType) {

        if (contentType == null) {
            return false;
        }

        String normalized = contentType.trim()
                .toLowerCase(Locale.ROOT);

        return VLM_SUPPORTED_IMAGE_TYPES.contains(normalized);
    }

    /**
     * Resolves the content type to persist.
     *
     * A recognized signature always takes precedence over
     * the MIME type supplied by the client.
     *
     * An unrecognized file declared as an image is stored
     * as application/octet-stream to prevent MIME spoofing
     * from triggering image analysis.
     */
    public static String resolveContentType(
            String detectedContentType,
            String declaredContentType
    ) {

        if (detectedContentType != null) {
            return detectedContentType;
        }

        if (isImageContentType(declaredContentType)) {
            return "application/octet-stream";
        }

        return declaredContentType;
    }

    /**
     * Backward-compatible image detection method.
     */
    public static boolean isImage(InputStream input)
            throws IOException {

        return isImageContentType(
                detectContentType(input)
        );
    }

    private static boolean isJpeg(byte[] header) {

        return header.length >= 3
                && unsigned(header[0]) == 0xFF
                && unsigned(header[1]) == 0xD8
                && unsigned(header[2]) == 0xFF;
    }

    private static boolean isPng(byte[] header) {

        byte[] signature = {
                (byte) 0x89, 0x50, 0x4E, 0x47,
                0x0D, 0x0A, 0x1A, 0x0A
        };

        return startsWith(header, signature);
    }

    private static boolean isGif(byte[] header) {

        return startsWithAscii(header, 0, "GIF87a")
                || startsWithAscii(header, 0, "GIF89a");
    }

    private static boolean isWebP(byte[] header) {

        return startsWithAscii(header, 0, "RIFF")
                && startsWithAscii(header, 8, "WEBP");
    }

    private static boolean isBmp(byte[] header) {

        // A BMP file must begin with the BM signature
        // and contain enough bytes for the file header and DIB size.
        if (!startsWithAscii(header, 0, "BM")
                || header.length < 18) {
            return false;
        }

        // Both reserved fields must be zero.
        if (unsigned(header[6]) != 0
                || unsigned(header[7]) != 0
                || unsigned(header[8]) != 0
                || unsigned(header[9]) != 0) {
            return false;
        }

        // Read the BMP file-header fields.
        long declaredFileSize =
                readUnsignedIntLittleEndian(header, 2);

        long pixelDataOffset =
                readUnsignedIntLittleEndian(header, 10);

        // Read the DIB header size.
        long dibHeaderSize =
                readUnsignedIntLittleEndian(header, 14);

        // Accept only recognized DIB header formats.
        if (!BMP_DIB_HEADER_SIZES.contains(dibHeaderSize)) {
            return false;
        }

        long dibHeaderEnd = 14L + dibHeaderSize;

        // The complete DIB header must be present.
        if (header.length < dibHeaderEnd) {
            return false;
        }

        // Validate the declared file size and pixel-data offset.
        return declaredFileSize >= dibHeaderEnd
                && pixelDataOffset >= dibHeaderEnd
                && pixelDataOffset < declaredFileSize;
    }
    private static boolean isTiff(
            byte[] header,
            long fileSizeBytes
    ) {

        if (header.length < 4) {
            return false;
        }

        boolean littleEndian =
                unsigned(header[0]) == 0x49
                        && unsigned(header[1]) == 0x49;

        boolean bigEndian =
                unsigned(header[0]) == 0x4D
                        && unsigned(header[1]) == 0x4D;

        if (!littleEndian && !bigEndian) {
            return false;
        }

        int magic = readTiffUnsignedShort(
                header,
                2,
                littleEndian
        );

        // Classic TIFF: 8-byte header.
        if (magic == 42) {

            if (header.length < 8) {
                return false;
            }

            long firstIfdOffset = readTiffUnsignedInt(
                    header,
                    4,
                    littleEndian
            );

            // Minimum classic TIFF IFD:
            // 2-byte entry count + 4-byte next-IFD offset.
            long minimumIfdSize = 6L;

            return firstIfdOffset >= 8
                    && (firstIfdOffset & 1L) == 0
                    && (
                    fileSizeBytes < 0
                            || (
                            fileSizeBytes >= minimumIfdSize
                                    && firstIfdOffset
                                    <= fileSizeBytes - minimumIfdSize
                    )
            );
        }

        // BigTIFF: 16-byte header.
        if (magic == 43) {

            if (header.length < 16) {
                return false;
            }

            int offsetSize = readTiffUnsignedShort(
                    header,
                    4,
                    littleEndian
            );

            int reserved = readTiffUnsignedShort(
                    header,
                    6,
                    littleEndian
            );

            if (offsetSize != 8 || reserved != 0) {
                return false;
            }

            long firstIfdOffset = readTiffUnsignedLong(
                    header,
                    8,
                    littleEndian
            );

            // Minimum BigTIFF IFD:
            // 8-byte entry count + 8-byte next-IFD offset.
            long minimumIfdSize = 16L;

            return firstIfdOffset >= 16
                    && (firstIfdOffset & 7L) == 0
                    && (
                    fileSizeBytes < 0
                            || (
                            fileSizeBytes >= minimumIfdSize
                                    && firstIfdOffset
                                    <= fileSizeBytes - minimumIfdSize
                    )
            );
        }

        return false;
    }
    private static int readTiffUnsignedShort(
            byte[] data,
            int offset,
            boolean littleEndian
    ) {

        int first = unsigned(data[offset]);
        int second = unsigned(data[offset + 1]);

        return littleEndian
                ? first | (second << 8)
                : (first << 8) | second;
    }


    private static long readTiffUnsignedInt(
            byte[] data,
            int offset,
            boolean littleEndian
    ) {

        long value = 0;

        if (littleEndian) {

            for (int i = 3; i >= 0; i--) {
                value = (value << 8)
                        | unsigned(data[offset + i]);
            }

        } else {

            for (int i = 0; i < 4; i++) {
                value = (value << 8)
                        | unsigned(data[offset + i]);
            }
        }

        return value;
    }


    private static long readTiffUnsignedLong(
            byte[] data,
            int offset,
            boolean littleEndian
    ) {

        int mostSignificantByte = littleEndian
                ? offset + 7
                : offset;

        // Java long cannot represent unsigned values
        // greater than Long.MAX_VALUE.
        if ((unsigned(data[mostSignificantByte]) & 0x80) != 0) {
            return -1L;
        }

        long value = 0;

        if (littleEndian) {

            for (int i = 7; i >= 0; i--) {
                value = (value << 8)
                        | unsigned(data[offset + i]);
            }

        } else {

            for (int i = 0; i < 8; i++) {
                value = (value << 8)
                        | unsigned(data[offset + i]);
            }
        }

        return value;
    }

    private static boolean isIco(byte[] header) {

        // ICONDIR is six bytes.
        if (header.length < 6 || !hasIcoSignature(header)) {
            return false;
        }

        // Reserved field must be zero.
        if (unsigned(header[0]) != 0
                || unsigned(header[1]) != 0) {
            return false;
        }

        // Only icon files are supported here.
        if (unsigned(header[2]) != 1
                || unsigned(header[3]) != 0) {
            return false;
        }

        int imageCount = unsigned(header[4])
                | (unsigned(header[5]) << 8);

        if (imageCount == 0) {
            return false;
        }

        long directoryEnd = 6L + (long) imageCount * 16L;

        // Every declared directory entry must be present.
        if (directoryEnd > header.length) {
            return false;
        }

        for (int i = 0; i < imageCount; i++) {

            int entryOffset = 6 + (i * 16);

            // ICONDIRENTRY reserved byte must be zero.
            if (unsigned(header[entryOffset + 3]) != 0) {
                return false;
            }

            long imageSize = readUnsignedIntLittleEndian(
                    header,
                    entryOffset + 8
            );

            long imageOffset = readUnsignedIntLittleEndian(
                    header,
                    entryOffset + 12
            );

            // Every image resource must have a non-empty size
            // and begin after the complete directory.
            if (imageSize == 0 || imageOffset < directoryEnd) {
                return false;
            }
        }

        return true;
    }
    private static boolean hasIcoSignature(byte[] header) {

        return header.length >= 4
                && unsigned(header[0]) == 0x00
                && unsigned(header[1]) == 0x00
                && unsigned(header[2]) == 0x01
                && unsigned(header[3]) == 0x00;
    }
    private static byte[] readCompleteIcoDirectory(
            InputStream input,
            byte[] header
    ) throws IOException {

        if (header.length < 6 || !hasIcoSignature(header)) {
            return header;
        }

        int imageCount = unsigned(header[4])
                | (unsigned(header[5]) << 8);

        if (imageCount == 0) {
            return header;
        }

        int requiredLength = (int) (
                6L + (long) imageCount * 16L
        );

        if (header.length >= requiredLength) {
            return header;
        }

        byte[] expanded = java.util.Arrays.copyOf(
                header,
                requiredLength
        );

        int additionalBytes = input.readNBytes(
                expanded,
                header.length,
                requiredLength - header.length
        );

        int totalLength = header.length + additionalBytes;

        return totalLength == requiredLength
                ? expanded
                : java.util.Arrays.copyOf(expanded, totalLength);
    }

    /**
     * Detects HEIC, HEIF and AVIF ISO Base Media File Formats.
     */
    private static String detectIsoBmffImage(byte[] header) {

        if (!startsWithAscii(header, 4, "ftyp")
                || header.length < 12) {
            return null;
        }

        boolean avif = false;
        boolean heic = false;
        boolean heif = false;

        String majorBrand = readBrand(header, 8);

        if ("avif".equals(majorBrand)
                || "avis".equals(majorBrand)) {
            avif = true;

        } else if ("heic".equals(majorBrand)
                || "heix".equals(majorBrand)
                || "hevc".equals(majorBrand)
                || "hevx".equals(majorBrand)) {
            heic = true;

        } else if ("heim".equals(majorBrand)
                || "heis".equals(majorBrand)
                || "mif1".equals(majorBrand)
                || "msf1".equals(majorBrand)) {
            heif = true;
        }

        // Compatible brands begin after the minor version.
        for (int offset = 16;
             offset + 4 <= header.length;
             offset += 4) {

            String brand = readBrand(header, offset);

            if ("avif".equals(brand)
                    || "avis".equals(brand)) {
                avif = true;

            } else if ("heic".equals(brand)
                    || "heix".equals(brand)
                    || "hevc".equals(brand)
                    || "hevx".equals(brand)) {
                heic = true;

            } else if ("heim".equals(brand)
                    || "heis".equals(brand)
                    || "mif1".equals(brand)
                    || "msf1".equals(brand)) {
                heif = true;
            }
        }

        // AVIF has priority because it may also advertise mif1.
        if (avif) {
            return "image/avif";
        }

        if (heic) {
            return "image/heic";
        }

        if (heif) {
            return "image/heif";
        }

        return null;
    }

    private static String readBrand(
            byte[] header,
            int offset
    ) {

        if (offset < 0 || offset + 4 > header.length) {
            return "";
        }

        return new String(
                header,
                offset,
                4,
                StandardCharsets.US_ASCII
        );
    }

    /**
     * Recognizes common SVG document headers.
     */
    private static boolean isSvg(byte[] header) {

        String text = new String(
                header,
                StandardCharsets.UTF_8
        ).replace("\uFEFF", "");

        text = text.stripLeading()
                .toLowerCase(Locale.ROOT);

        if (text.startsWith("<?xml")) {

            int declarationEnd = text.indexOf("?>");

            if (declarationEnd < 0) {
                return false;
            }

            text = text.substring(declarationEnd + 2)
                    .stripLeading();
        }

        while (text.startsWith("<!--")) {

            int commentEnd = text.indexOf("-->");

            if (commentEnd < 0) {
                return false;
            }

            text = text.substring(commentEnd + 3)
                    .stripLeading();
        }

        return startsWithSvgElement(text)
                || text.startsWith("<!doctype svg");
    }

    private static boolean startsWithSvgElement(String text) {

        if (!text.startsWith("<svg")) {
            return false;
        }

        if (text.length() == 4) {
            return true;
        }

        char next = text.charAt(4);

        return Character.isWhitespace(next)
                || next == '>'
                || next == '/';
    }

    private static boolean isPdf(byte[] header) {

        return startsWithAscii(header, 0, "%PDF-");
    }

    private static boolean startsWith(
            byte[] data,
            byte[] signature
    ) {

        if (data.length < signature.length) {
            return false;
        }

        for (int index = 0; index < signature.length; index++) {

            if (data[index] != signature[index]) {
                return false;
            }
        }

        return true;
    }

    private static boolean startsWithAscii(
            byte[] data,
            int offset,
            String expected
    ) {

        if (offset < 0
                || offset + expected.length() > data.length) {
            return false;
        }

        for (int index = 0; index < expected.length(); index++) {

            if (data[offset + index] != (byte) expected.charAt(index)) {
                return false;
            }
        }

        return true;
    }

    private static int unsigned(byte value) {

        return value & 0xFF;
    }

    private static long readUnsignedIntLittleEndian(
            byte[] data,
            int offset
    ) {

        return (long) unsigned(data[offset])
                | ((long) unsigned(data[offset + 1]) << 8)
                | ((long) unsigned(data[offset + 2]) << 16)
                | ((long) unsigned(data[offset + 3]) << 24);
    }
}