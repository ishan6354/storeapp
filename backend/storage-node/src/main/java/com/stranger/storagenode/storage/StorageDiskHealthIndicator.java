package com.stranger.storagenode.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component
public class StorageDiskHealthIndicator implements HealthIndicator {

    private final NodeStorageService nodeStorageService;

    private final long minimumFreeSpaceBytes;

    public StorageDiskHealthIndicator(
            NodeStorageService nodeStorageService,
            @Value("${storeapp.storage.minimum-free-bytes:104857600}")
            long minimumFreeSpaceBytes
    ) {
        this.nodeStorageService = nodeStorageService;
        this.minimumFreeSpaceBytes = minimumFreeSpaceBytes;
    }

    @Override
    public Health health() {

        // Check whether the storage filesystem is writable
        // and has enough available disk space.
        StorageReadiness readiness =
                nodeStorageService.checkReadiness(minimumFreeSpaceBytes);

        // A storage node must satisfy both conditions to receive traffic.
        Health.Builder health = readiness.isReady()
                ? Health.up()
                : Health.down();

        // Include filesystem diagnostics in the health response.
        return health
                .withDetail("writable", readiness.writable())
                .withDetail("sufficientSpace", readiness.sufficientSpace())
                .withDetail("usableSpaceBytes", readiness.usableSpaceBytes())
                .withDetail("minimumFreeSpaceBytes", minimumFreeSpaceBytes)
                .withDetail("detail", readiness.detail())
                .build();
    }
}