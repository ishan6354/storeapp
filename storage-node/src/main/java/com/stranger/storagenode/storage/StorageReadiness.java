package com.stranger.storagenode.storage;

// Describes whether this node's filesystem is ready for storage operations.
public record StorageReadiness(

        // Whether the node successfully performed a filesystem write.
        boolean writable,

        // Whether sufficient disk space is available.
        boolean sufficientSpace,

        // Currently available disk space in bytes.
        long usableSpaceBytes,

        // Explains the readiness result.
        String detail

) {

    // A node is ready only when both conditions are satisfied.
    public boolean isReady() {
        return writable && sufficientSpace;
    }
}
