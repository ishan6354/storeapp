package com.stranger.application.repository;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StoredObjectRepository
        extends JpaRepository<StoredObject, UUID> {

    Optional<StoredObject> findByIdAndStatus(
            UUID id,
            ObjectStatus status
    );

    Page<StoredObject> findAllByStatus(
            ObjectStatus status,
            Pageable pageable
    );

    List<StoredObject> findAllByStatus(ObjectStatus status);
}