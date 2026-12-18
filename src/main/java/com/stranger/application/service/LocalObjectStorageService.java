package com.stranger.application.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;

@Service
public class LocalObjectStorageService {

    private final Path rootDirectory;

    public LocalObjectStorageService(
            @Value("${storix.storage.root:./data/objects}")
            String rootDirectory
    ) throws IOException {

        this.rootDirectory = Path.of(rootDirectory)
                .toAbsolutePath()
                .normalize();

        Files.createDirectories(this.rootDirectory);
    }

    public void store(UUID objectId, MultipartFile file) throws IOException {

        Path destination = getObjectPath(objectId);

        try (InputStream input = file.getInputStream()) {

            Files.copy(input, destination);

        } catch (IOException exception) {

            try {
                Files.deleteIfExists(destination);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            throw exception;
        }
    }

    public Resource load(UUID objectId) throws IOException {

        Path objectPath = getObjectPath(objectId);

        if (!Files.isRegularFile(objectPath)) {
            throw new NoSuchFileException(objectId.toString());
        }

        return new FileSystemResource(objectPath);
    }

    public void delete(UUID objectId) throws IOException {

        Files.deleteIfExists(getObjectPath(objectId));
    }

    private Path getObjectPath(UUID objectId) {

        return rootDirectory.resolve(objectId.toString()).normalize();
    }
}