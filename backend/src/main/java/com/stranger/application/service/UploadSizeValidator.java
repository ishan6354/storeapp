package com.stranger.application.service;

import com.stranger.application.exception.InvalidUploadException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

@Component
public class UploadSizeValidator {

    private static final long DEFAULT_MAX_IMAGE_SIZE_BYTES =
            10L * 1024 * 1024;

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "jpe", "jfif",
            "png", "gif", "webp",
            "bmp", "dib",
            "tif", "tiff",
            "ico", "cur", "icns",
            "svg",
            "heic", "heif", "avif", "avifs",
            "jp2", "j2c", "j2k", "jpc", "jpf", "jpx",
            "pcx", "psd", "qoi",
            "pbm", "pfm", "pgm", "pnm", "ppm",
            "sgi", "bw", "rgb", "rgba",
            "tga", "icb", "vda", "vst",
            "ras", "xbm", "xpm",
            "blp", "dds"
    );

    private final long maxTotalSizeBytes;
    private final long maxImageSizeBytes;

    /**
     * Spring constructor.
     */
    @Autowired
    public UploadSizeValidator(
            @Value("${storeapp.upload.max-total-size-bytes:1073741824}")
            long maxTotalSizeBytes,

            @Value("${storeapp.upload.max-image-size-bytes:10485760}")
            long maxImageSizeBytes
    ) {

        if (maxTotalSizeBytes <= 0) {
            throw new IllegalStateException(
                    "Maximum total upload size must be greater than zero."
            );
        }

        if (maxImageSizeBytes <= 0) {
            throw new IllegalStateException(
                    "Maximum image upload size must be greater than zero."
            );
        }

        if (maxImageSizeBytes > maxTotalSizeBytes) {
            throw new IllegalStateException(
                    "Maximum image upload size cannot exceed "
                            + "the maximum total upload size."
            );
        }

        this.maxTotalSizeBytes = maxTotalSizeBytes;
        this.maxImageSizeBytes = maxImageSizeBytes;
    }

    /**
     * Backward-compatible constructor for existing tests.
     */
    public UploadSizeValidator(long maxTotalSizeBytes) {

        this(
                maxTotalSizeBytes,
                DEFAULT_MAX_IMAGE_SIZE_BYTES
        );
    }

    /**
     * Validates the general upload size.
     */
    /**
     * Validates upload size using the detected file signature.
     *
     * Recognized signatures take priority over client metadata.
     * Unknown formats use filename and declared MIME type as fallback.
     */
    public void validateDetectedContent(
            long totalSizeBytes,
            String filename,
            String declaredContentType,
            String detectedContentType
    ) {

        validate(totalSizeBytes);

        boolean image;

        if (detectedContentType != null
                && !detectedContentType.isBlank()) {

            image = FileSignatureDetector.isImageContentType(
                    detectedContentType
            );

        } else {

            boolean declaredAsImage = declaredContentType != null
                    && declaredContentType.trim()
                    .toLowerCase(Locale.ROOT)
                    .startsWith("image/");

            image = isImageFilename(filename) || declaredAsImage;
        }

        if (image) {
            validateImageSize(totalSizeBytes);
        }
    }
    public void validate(long totalSizeBytes) {

        if (totalSizeBytes <= 0) {
            throw new InvalidUploadException(
                    "File size must be greater than zero."
            );
        }

        if (totalSizeBytes > maxTotalSizeBytes) {
            throw new InvalidUploadException(
                    "File exceeds the maximum allowed upload size of "
                            + maxTotalSizeBytes + " bytes."
            );
        }
    }

    /**
     * Validates the image-specific limit after the actual file
     * signature has established that the uploaded file is an image.
     */
    public void validateImageSize(long totalSizeBytes) {

        validate(totalSizeBytes);

        if (totalSizeBytes > maxImageSizeBytes) {

            throw new InvalidUploadException(
                    "Image exceeds the maximum allowed upload size of "
                            + maxImageSizeBytes + " bytes."
            );
        }
    }

    /**
     * Validates the general and image-specific upload limits
     * using the filename and declared content type.
     *
     * Retained for existing callers that need preliminary validation.
     */
    public void validate(
            long totalSizeBytes,
            String filename,
            String contentType
    ) {

        validate(totalSizeBytes);

        boolean imageByExtension = isImageFilename(filename);

        boolean imageByContentType = contentType != null
                && contentType.trim()
                .toLowerCase(Locale.ROOT)
                .startsWith("image/");

        if ((imageByExtension || imageByContentType)
                && totalSizeBytes > maxImageSizeBytes) {

            throw new InvalidUploadException(
                    "Image exceeds the maximum allowed upload size of "
                            + maxImageSizeBytes + " bytes."
            );
        }
    }

    /**
     * Identifies image filenames using their extensions.
     */
    public boolean isImageFilename(String filename) {

        if (filename == null || filename.isBlank()) {
            return false;
        }

        int separator = filename.lastIndexOf('.');

        if (separator < 0 || separator == filename.length() - 1) {
            return false;
        }

        String extension = filename.substring(separator + 1)
                .toLowerCase(Locale.ROOT);

        return IMAGE_EXTENSIONS.contains(extension);
    }
}