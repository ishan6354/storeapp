package com.stranger.storagenode.api;




import com.stranger.storagenode.api.response.NodeHealthResponse;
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

    public NodeHealthController(
            @Value("${storeapp.node.id}") String nodeId
    ) {
        this.nodeId = nodeId;
    }

    // Allows the coordinator to check whether this node is operational.
    @GetMapping("/health")
    public ResponseEntity<NodeHealthResponse> checkHealth() {

        NodeHealthResponse response = new NodeHealthResponse(
                nodeId,
                "UP",
                Instant.now()
        );

        return ResponseEntity.ok(response);
    }
}
