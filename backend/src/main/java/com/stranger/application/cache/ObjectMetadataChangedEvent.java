package com.stranger.application.cache;

import java.util.UUID;

// Signals that an object's cached metadata is no longer reliable.
public record ObjectMetadataChangedEvent(UUID objectId) {
}
