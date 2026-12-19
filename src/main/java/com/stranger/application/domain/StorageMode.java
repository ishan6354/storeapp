package com.stranger.application.domain;

// Identifies where an object's permanent data is stored.
public enum StorageMode {

    // Object is stored on the coordinator's local filesystem.
    LOCAL,

    // Object is stored across independent storage nodes.
    DISTRIBUTED
}