package com.stranger.application.ai.rag.domain;

import java.util.Locale;

/**
 * Identifies the type of content being indexed.
 */
public enum DocumentSourceType {

    DOCUMENT,

    IMAGE;

    /**
     * Convert the Java enum into the lowercase value
     * expected by the Python RAG service and Qdrant.
     *
     * DOCUMENT -> document
     * IMAGE    -> image
     */
    public String toExternalValue() {

        return name().toLowerCase(Locale.ROOT);
    }
}