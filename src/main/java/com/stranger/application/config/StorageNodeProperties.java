package com.stranger.application.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "storeapp")
public record StorageNodeProperties(
        List<Node> nodes
) {

    // Represents one configured storage node.
    public record Node(
            String id,
            String baseUrl
    ) {
    }
}
