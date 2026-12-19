package com.stranger.application.websocket.dto;

public enum UploadProgressEventType {

    UPLOAD_INITIALIZED,

    PART_RECEIVED,

    DISTRIBUTION_STARTED,

    REPLICA_STORED,

    CHUNK_DISTRIBUTED,

    UPLOAD_COMPLETED,

    UPLOAD_FAILED,

    UPLOAD_RETRY_REQUIRED
}
