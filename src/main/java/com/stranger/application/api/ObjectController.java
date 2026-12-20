package com.stranger.application.api;

import com.stranger.application.api.dto.response.ObjectAvailabilityResponse;
import com.stranger.application.api.dto.response.ObjectPageResponse;
import com.stranger.application.api.dto.response.ObjectResponse;

import com.stranger.application.cache.ObjectMetadataCacheEntry;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.service.ObjectAvailabilityAssessment;
import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.service.ObjectService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;

import org.springframework.data.domain.Page;
import org.springframework.http.*;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/objects")
@RequiredArgsConstructor
public class ObjectController {

    private final ObjectService objectService;

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ObjectResponse> upload(
            @RequestParam("file") MultipartFile file
    ) throws IOException {

        StoredObject object = objectService.upload(file);

        ObjectResponse response = ObjectResponse.from(object);

        return ResponseEntity
                .created(URI.create("/api/objects/" + object.getId()))
                .body(response);
    }


    @GetMapping("/{objectId}")
    public ResponseEntity<Resource> download(
            @PathVariable UUID objectId
    ) throws IOException {

        ObjectDownload download = objectService.download(objectId);

        StoredObject metadata = download.metadata();

        MediaType contentType = resolveContentType(
                metadata.getContentType()
        );

        return ResponseEntity.ok()
                .contentType(contentType)
                .contentLength(metadata.getSizeBytes())
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(metadata.getOriginalFilename())
                                .build()
                                .toString()
                )
                .header("X-Content-Type-Options", "nosniff")
                .body(download.resource());
    }

    @GetMapping("/{objectId}/metadata")
    public ResponseEntity<ObjectResponse> getObjectMetadata(
            @PathVariable UUID objectId
    ) {

        // Retrieve metadata through the Redis cache.
        ObjectMetadataCacheEntry metadata =
                objectService.getCachedMetadata(objectId);

        // Convert it into the existing API response.
        return ResponseEntity.ok(ObjectResponse.from(metadata));
    }

    @DeleteMapping("/{objectId}")
    public ResponseEntity<Void> delete(
            @PathVariable UUID objectId
    ) throws IOException {

        objectService.delete(objectId);

        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{objectId}/availability")
    public ResponseEntity<ObjectAvailabilityResponse> getObjectAvailability(
            @PathVariable UUID objectId
    ) {

        ObjectAvailabilityAssessment assessment =
                objectService.getAvailability(objectId);

        return ResponseEntity.ok(
                ObjectAvailabilityResponse.from(assessment)
        );
    }

    @GetMapping
    public ResponseEntity<ObjectPageResponse> listObjects(

            @RequestParam(defaultValue = "0") int page,

            @RequestParam(defaultValue = "20") int size

    ) {

        Page<StoredObject> objects =
                objectService.listActiveObjects(page, size);

        return ResponseEntity.ok(
                ObjectPageResponse.from(objects)
        );
    }



    private MediaType resolveContentType(String contentType) {

        if (contentType == null || contentType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }

        try {
            return MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException exception) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}