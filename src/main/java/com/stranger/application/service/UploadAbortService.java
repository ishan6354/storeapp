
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
    private final ObjectService objectService;

    public UploadAbortService(
            UploadSessionService sessionService,
            UploadPartRepository partRepository,
            PartStorageService partStorageService,
            ObjectService objectService
    ) {
        this.sessionService = sessionService;
        this.partRepository = partRepository;
        this.partStorageService = partStorageService;
        this.objectService = objectService;
    }


    public void abort(UUID uploadId, UUID ownerId) throws IOException {

        // STEP 1: Verify ownership, mark the upload ABORTED,
        // mark its object FAILED, and retrieve the object ID.
        UUID objectId = sessionService.prepareAbort(uploadId, ownerId);

        // STEP 2: Remove temporary upload files from coordinator storage.
        partStorageService.deleteUpload(uploadId);

        // STEP 3: Remove temporary upload-part metadata.
        partRepository.deleteAllById_UploadId(uploadId);

        // STEP 4: Delete distributed chunks from the storage nodes.
        //
        // The deletion coordinator changes FAILED -> DELETING,
        // coordinates physical deletion, and removes database metadata.
        //
        // If physical deletion fails, the object remains DELETING
        // so ObjectDeletionRecoveryWorker can retry later.
        objectService.deleteForRecovery(objectId);
    }
}
