package com.stranger.application.ai.controller;

import com.stranger.application.ai.service.AiImagePreviewLifecycleService;
import com.stranger.application.ai.service.AiImagePreviewSaveService;
import com.stranger.application.api.dto.response.ObjectResponse;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.domain.StoredObject;

import lombok.RequiredArgsConstructor;

import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.security.core.annotation.AuthenticationPrincipal;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

/**
 * Exposes authenticated operations for generated image previews.
 *
 * BASE URL:
 * /api/ai/previews
 *
 * Preview files remain temporary until the owner explicitly saves them.
 */
@RestController
@RequestMapping("/api/ai/previews")
@RequiredArgsConstructor
public class AiImagePreviewController {

    private final AiImagePreviewLifecycleService previewLifecycleService;

    private final AiImagePreviewSaveService previewSaveService;


    /**
     * Retrieves a temporary PNG preview.
     *
     * GET /api/ai/previews/{previewId}/content
     */
    @GetMapping(
            value = "/{previewId}/content",
            produces = MediaType.IMAGE_PNG_VALUE
    )
    public ResponseEntity<Resource> getPreviewContent(
            @PathVariable UUID previewId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        Resource resource = previewLifecycleService.loadContent(
                previewId,
                principal.userId()
        );

        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .contentLength(resource.contentLength())
                .cacheControl(CacheControl.noStore())
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline()
                                .filename("preview.png")
                                .build()
                                .toString()
                )
                .header(
                        "X-Content-Type-Options",
                        "nosniff"
                )
                .body(resource);
    }


    /**
     * Saves a preview as a permanent StoreApp object.
     *
     * POST /api/ai/previews/{previewId}/save
     *
     * Repeated requests return the same permanent object.
     * The existing object lifecycle queues VLM analysis after activation.
     */
    @PostMapping("/{previewId}/save")
    public ResponseEntity<ObjectResponse> savePreview(
            @PathVariable UUID previewId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) throws IOException {

        StoredObject object = previewSaveService.save(
                previewId,
                principal.userId()
        );

        return ResponseEntity.ok()
                .location(URI.create("/api/objects/" + object.getId()))
                .body(ObjectResponse.from(object));
    }


    /**
     * Discards a temporary preview.
     *
     * DELETE /api/ai/previews/{previewId}
     */
    @DeleteMapping("/{previewId}")
    public ResponseEntity<Void> discardPreview(
            @PathVariable UUID previewId,
            @AuthenticationPrincipal StoreAppUserPrincipal principal
    ) {

        previewLifecycleService.discard(
                previewId,
                principal.userId()
        );

        return ResponseEntity.noContent().build();
    }
}