package com.stranger.application.repository;

import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadPartId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

public interface UploadPartRepository extends JpaRepository<UploadPart, UploadPartId> {

    // Retrieve all parts belonging to an upload, ordered by part number.
    List<UploadPart> findAllById_UploadIdOrderById_PartNumberAsc(
            UUID uploadId
    );

    // Count how many parts have been successfully recorded.
    long countById_UploadId(UUID uploadId);

    // Check whether a particular part already exists.
    boolean existsById_UploadIdAndId_PartNumber(
            UUID uploadId,
            int partNumber
    );

    // Delete all parts belonging to an upload session.
    @Transactional
    long deleteAllById_UploadId(UUID uploadId);
}
