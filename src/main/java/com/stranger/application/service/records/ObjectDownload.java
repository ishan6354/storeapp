package com.stranger.application.service.records;
import com.stranger.application.domain.StoredObject;
import org.springframework.core.io.Resource;

public record ObjectDownload(
        StoredObject metadata,
        Resource resource
) {
}