package com.stranger.application.ai.domain;

/**
 * Defines the AI operations supported by StoreApp.
 *
 * Some operations are internal pipeline operations and
 * must never be requested directly through the public API.
 */
public enum AiJobType {

    // INTERNAL: Generate image descriptions using the local VLM.
    IMAGE_ANALYSIS,

    // INTERNAL: Embed VLM descriptions and index them in Qdrant.
    IMAGE_INDEXING,

    // PUBLIC: Extract and index documents for RAG.
    DOCUMENT_INDEXING,

    // PUBLIC: Answer questions using retrieved document context.
    RAG_QUESTION,

    // PUBLIC: Generate images using Stable Diffusion.
    IMAGE_GENERATION;

    /**
     * Returns whether this job is an internal backend operation.
     *
     * Internal jobs must not be created, listed, retrieved,
     * or cancelled through the public AI job API.
     */
    public boolean isInternal() {

        return this == IMAGE_ANALYSIS
                || this == IMAGE_INDEXING;
    }
}