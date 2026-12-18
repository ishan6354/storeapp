package com.stranger.application.api;

import com.stranger.application.api.dto.response.ObjectResponse;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.service.ObjectDownload;
import com.stranger.application.service.ObjectService;
import org.springframework.core.io.Resource;

import org.springframework.http.*;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/objects")
public class ObjectController {

    private final ObjectService objectService;

    public ObjectController(ObjectService objectService) {
        this.objectService = objectService;
    }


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
    public ResponseEntity<ObjectResponse> getMetadata(
            @PathVariable UUID objectId
    ) {

        StoredObject object = objectService.getMetadata(objectId);

        return ResponseEntity.ok(ObjectResponse.from(object));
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