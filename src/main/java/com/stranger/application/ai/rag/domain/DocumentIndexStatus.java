package com.stranger.application.ai.rag.domain;

/**
 * Lifecycle states of a document indexing version.
 */
public enum DocumentIndexStatus {

    // A worker is extracting, embedding and storing document chunks.
    INDEXING,

    // This version is currently searchable.
    PUBLISHED,

    // A newer version has replaced this version.
    SUPERSEDED,

    // Indexing failed before publication.
    FAILED
}