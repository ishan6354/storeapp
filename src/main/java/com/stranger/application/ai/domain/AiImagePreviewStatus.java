package com.stranger.application.ai.domain;

/**
 * Lifecycle of a generated image preview.
 *
 * READY:
 * Available for the owner to save or discard.
 *
 * SAVED:
 * Converted into a permanent StoreApp object.
 *
 * DISCARDED:
 * Explicitly discarded by the owner.
 *
 * EXPIRED:
 * Automatically expired after its retention period.
 */
public enum AiImagePreviewStatus {

    READY,

    SAVED,

    DISCARDED,

    EXPIRED
}