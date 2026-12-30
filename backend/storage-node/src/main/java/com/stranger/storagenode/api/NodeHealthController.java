package com.stranger.storagenode.api;

import com.stranger.storagenode.api.response.NodeHealthResponse;
import com.stranger.storagenode.storage.NodeStorageService;
import com.stranger.storagenode.storage.StorageReadiness;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/internal/v1")
public class NodeHealthController {

    private final String nodeId;

    private final NodeStorageService storageService;

    private final long minimumFreeSpaceBytes;

    public NodeHealthController(
            @Value("${storeapp.node.id}") String nodeId,
            NodeStorageService storageService,
            @Value("${storeapp.storage.minimum-free-bytes:104857600}")
            long minimumFreeSpaceBytes
    ) {

        this.nodeId = nodeId;
        this.storageService = storageService;
        this.minimumFreeSpaceBytes = minimumFreeSpaceBytes;
    }

    // Check whether this storage node can actually store chunks.
    @GetMapping("/health")
    public ResponseEntity<NodeHealthResponse> checkHealth() {

        // Perform the filesystem readiness check.
        StorageReadiness readiness = storageService.checkReadiness(
                minimumFreeSpaceBytes
        );

        // A node is UP only when its filesystem is writable
        // and it has sufficient free disk space.
        String status = readiness.isReady() ? "UP" : "DOWN";

        NodeHealthResponse response = new NodeHealthResponse(
                nodeId,
                status,
                Instant.now(),
                readiness.writable(),
                readiness.sufficientSpace(),
                readiness.usableSpaceBytes(),
                readiness.detail()
        );

        return ResponseEntity.ok(response);
    }
}