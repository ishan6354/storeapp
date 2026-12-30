package com.stranger.application.ai.validation;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.InvalidRequestException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Validates stored objects before they enter the RAG indexing pipeline.
 *
 * Supported document formats:
 * - PDF
 * - Plain text
 * - Markdown
 *
 * Actual file contents are validated separately by the Python service.
 */
@Component
public class DocumentIndexingValidator {

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            "pdf",
            "txt",
            "md"
    );

    @Value("${storeapp.ai.rag.max-document-size-bytes:26214400}")
    private long maximumDocumentSizeBytes = 25L * 1024 * 1024;

    /**
     * Validates the document metadata stored by StoreApp.
     *
     * Enforces the same maximum used by the Java RAG indexing pipeline.
     * The general multipart transport limit remains independent.
     */
    public void validate(StoredObject object) {

        if (object == null) {
            throw new InvalidRequestException(
                    "Document object is required."
            );
        }

        // Validate the original filename.
        String filename = object.getOriginalFilename();

        if (filename == null || filename.isBlank()) {
            throw new InvalidRequestException(
                    "Document filename is missing."
            );
        }

        int extensionSeparator = filename.lastIndexOf('.');

        if (extensionSeparator <= 0
                || extensionSeparator == filename.length() - 1) {

            throw new InvalidRequestException(
                    "Document must have a supported file extension."
            );
        }

        String extension = filename
                .substring(extensionSeparator + 1)
                .toLowerCase(Locale.ROOT);

        if (!SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new InvalidRequestException(
                    "Unsupported document format. "
                            + "Supported formats are PDF, TXT and Markdown."
            );
        }

        // Validate the actual stored document size before job creation.
        long documentSize = object.getSizeBytes();

        if (documentSize <= 0) {
            throw new InvalidRequestException(
                    "Document cannot be empty."
            );
        }

        if (maximumDocumentSizeBytes <= 0) {
            throw new IllegalStateException(
                    "Maximum RAG document size must be positive."
            );
        }

        if (documentSize > maximumDocumentSizeBytes) {
            throw new InvalidRequestException(
                    "Document exceeds the configured maximum RAG indexing size."
            );
        }
    }
}