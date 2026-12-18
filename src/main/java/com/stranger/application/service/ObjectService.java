package com.stranger.application.service;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.exception.InvalidUploadException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.domain.StoredObject;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ObjectService {

    private final StoredObjectRepository objectRepository;
    private final LocalObjectStorageService storageService;

    public StoredObject getMetadata(UUID objectId) {

        return objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));
    }


    public StoredObject upload(MultipartFile file) throws IOException {

        if (file == null || file.isEmpty()) {
            throw new InvalidUploadException("Uploaded file is empty.");
        }

        String filename = sanitizeFilename(file.getOriginalFilename());

        StoredObject object = new StoredObject(
                filename,
                file.getContentType(),
                file.getSize()
        );

        // 1. Register the object in PostgreSQL.
        StoredObject savedObject = objectRepository.saveAndFlush(object);

        try {

            // 2. Save actual file contents on disk.
            storageService.store(savedObject.getId(), file);

            // 3. Mark the object as available.
            savedObject.markActive();

            // 4. Update PostgreSQL.
            return objectRepository.saveAndFlush(savedObject);

        } catch (IOException | RuntimeException exception) {

            // Clean up any partially written file.
            try {
                storageService.delete(savedObject.getId());
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            // Mark the object as failed.
            try {
                savedObject.markFailed();
                objectRepository.saveAndFlush(savedObject);
            } catch (RuntimeException statusException) {
                exception.addSuppressed(statusException);
            }

            throw exception;
        }
    }


    public ObjectDownload download(UUID objectId) throws IOException {

        // 1. Retrieve metadata of an ACTIVE object.
        StoredObject object = objectRepository
                .findByIdAndStatus(objectId, ObjectStatus.ACTIVE)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // 2. Retrieve actual file from disk.
        Resource resource = storageService.load(objectId);

        return new ObjectDownload(object, resource);
    }


    private String sanitizeFilename(String filename) {

        if (filename == null || filename.isBlank()) {
            return "unnamed";
        }

        // Remove any client-supplied directory path.
        String normalized = filename.replace('\\', '/');

        String sanitized = normalized.substring(
                normalized.lastIndexOf('/') + 1
        );

        return sanitized.isBlank() ? "unnamed" : sanitized;
    }
}