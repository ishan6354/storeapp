package com.stranger.application.cache;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;

@Component
@RequiredArgsConstructor
public class ObjectMetadataCacheListener {

    private final ObjectMetadataCacheService cacheService;

    // Invalidate Redis only after the database transaction commits.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMetadataChanged(ObjectMetadataChangedEvent event) {

        cacheService.evict(event.objectId());
    }
}
