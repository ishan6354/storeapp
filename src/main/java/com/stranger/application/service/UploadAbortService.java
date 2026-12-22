package com.stranger.application.service;

import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.storage.PartStorageService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.UUID;

@Service
public class UploadAbortService {

    private final UploadSessionService sessionService;
    private final UploadPartRepository partRepository;
    private final PartStorageService partStorageService;

    public UploadAbortService(
            UploadSessionService sessionService,
            UploadPartRepository partRepository,
            PartStorageService partStorageService
    ) {
        this.sessionService = sessionService;
        this.partRepository = partRepository;
        this.partStorageService = partStorageService;
    }


    public void abort(UUID uploadId, UUID ownerId) throws IOException {

        // 1. Mark the session ABORTED and its object FAILED.
        // This transaction completes before physical cleanup begins.
        // Verify ownership before changing the upload session.
        sessionService.prepareAbort(uploadId, ownerId);

        // 2. Remove all temporary chunk files.
        partStorageService.deleteUpload(uploadId);

        // 3. Remove chunk metadata from PostgreSQL.
        partRepository.deleteAllById_UploadId(uploadId);
    }
}
