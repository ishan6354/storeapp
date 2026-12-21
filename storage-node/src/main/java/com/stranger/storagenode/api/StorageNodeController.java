package com.stranger.storagenode.api;

import com.stranger.storagenode.exception.InvalidChunkException;
import com.stranger.storagenode.storage.NodeStorageService;
import com.stranger.storagenode.storage.StoredChunk;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/internal/v1/objects")
public class StorageNodeController {

    private final NodeStorageService storageService;

    public StorageNodeController(NodeStorageService storageService) {
        this.storageService = storageService;
    }

    // Receive a chunk from the coordinator and store it on this node.
    @PutMapping("/{objectId}/chunks/{chunkNumber}")
    public ResponseEntity<StoredChunk> storeChunk(
            @PathVariable UUID objectId,
            @PathVariable int chunkNumber,
            @RequestParam("file") MultipartFile file
    ) throws IOException {



        // Reject empty chunks with HTTP 400 Bad Request.
        if (file.isEmpty()) {
            throw new InvalidChunkException(
                    "Chunk cannot be empty."
            );
        }

        // Pass the uploaded stream directly to the storage service.
        StoredChunk storedChunk = storageService.store(
                objectId,
                chunkNumber,
                file.getInputStream()
        );

        return ResponseEntity.ok(storedChunk);
    }

    // Delete all physical data belonging to an object on this node.
    @DeleteMapping("/{objectId}")
    public ResponseEntity<Void> deleteObject(
            @PathVariable UUID objectId
    ) throws IOException {

        storageService.deleteObject(objectId);

        return ResponseEntity.noContent().build();
    }

    // Retrieve a previously stored chunk.
    @GetMapping("/{objectId}/chunks/{chunkNumber}")
    public ResponseEntity<Resource> loadChunk(
            @PathVariable UUID objectId,
            @PathVariable int chunkNumber
    ) throws IOException {

        Resource resource = storageService.load(objectId, chunkNumber);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"chunk-" + chunkNumber + ".bin\""
                )
                .body(resource);
    }

    // Delete a particular chunk from this node.
    @DeleteMapping("/{objectId}/chunks/{chunkNumber}")
    public ResponseEntity<Void> deleteChunk(
            @PathVariable UUID objectId,
            @PathVariable int chunkNumber
    ) throws IOException {

        storageService.delete(objectId, chunkNumber);

        return ResponseEntity.noContent().build();
    }
}
