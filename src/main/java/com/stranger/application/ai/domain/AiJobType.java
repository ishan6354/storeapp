package com.stranger.application.ai.domain;

/**
 * Defines the AI operations supported by StoreApp.
 */
public enum AiJobType {

    // Vision-Language Model image understanding.
    IMAGE_ANALYSIS,

    // Extract and index documents for RAG.
    DOCUMENT_INDEXING,

    // Answer questions using retrieved document context.
    RAG_QUESTION,

    // Generate images using Stable Diffusion.
    IMAGE_GENERATION
}