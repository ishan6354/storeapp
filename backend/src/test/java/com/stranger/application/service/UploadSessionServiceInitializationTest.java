package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.domain.*;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.storage.PartStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.util.UUID;

@ExtendWith(MockitoExtension.class)
class UploadSessionServiceInitializationTest {

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private UploadSessionRepository sessionRepository;

    @Mock
    private UploadPartRepository partRepository;

    @Mock
    private PartStorageService partStorageService;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    private UploadSessionService uploadSessionService;

    @BeforeEach
    void setUp() {
        // Use a 1 KB chunk size and a 24-hour session lifetime.
        uploadSessionService = new UploadSessionService(
                objectRepository,
                sessionRepository,
                partRepository,
                partStorageService,
                applicationEventPublisher,
                new UploadSizeValidator(1073741824L),
                1024L,
                24L,30L,
                org.mockito.Mockito.mock(AiJobService.class)
        );
    }

    @Test
    void shouldRejectMultipartFilenameLongerThan255Characters() {

        assertThrows(
                com.stranger.application.exception.InvalidUploadException.class,
                () -> uploadSessionService.initializeUpload(
                        "f".repeat(256),
                        "application/pdf",
                        1024L,
                        UUID.randomUUID()
                )
        );

        verifyNoInteractions(
                objectRepository,
                sessionRepository,
                applicationEventPublisher
        );
    }

    @Test
    void shouldRejectMultipartContentTypeLongerThan255Characters() {

        assertThrows(
                com.stranger.application.exception.InvalidUploadException.class,
                () -> uploadSessionService.initializeUpload(
                        "document.pdf",
                        "x".repeat(256),
                        1024L,
                        UUID.randomUUID()
                )
        );

        verifyNoInteractions(
                objectRepository,
                sessionRepository,
                applicationEventPublisher
        );
    }

    @Test
    void shouldAcceptMultipartMetadataExactlyAt255Characters() {

        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(sessionRepository.saveAndFlush(any(UploadSession.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        String filename = "f".repeat(255);
        String contentType = "x".repeat(255);

        uploadSessionService.initializeUpload(
                filename,
                contentType,
                1024L,
                UUID.randomUUID()
        );

        ArgumentCaptor<StoredObject> captor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).saveAndFlush(captor.capture());

        assertEquals(filename, captor.getValue().getOriginalFilename());
        assertEquals(contentType, captor.getValue().getContentType());
    }
    @Test
    void shouldCreateDistributedObjectInUploadingState() {

        UUID ownerId = UUID.randomUUID();

        // Return the same object that the service attempts to persist.
        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(sessionRepository.saveAndFlush(any(UploadSession.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        // Initialize a distributed multipart upload.
        UploadSession session = uploadSessionService.initializeUpload(
                "document.pdf",
                "application/pdf",
                2048L,
                ownerId
        );

        // Capture the StoredObject persisted during initialization.
        ArgumentCaptor<StoredObject> objectCaptor =
                ArgumentCaptor.forClass(StoredObject.class);

        verify(objectRepository).saveAndFlush(objectCaptor.capture());

        StoredObject savedObject = objectCaptor.getValue();

        // The object must be DISTRIBUTED before any chunks are uploaded.
        assertEquals(StorageMode.DISTRIBUTED, savedObject.getStorageMode());

        // It must still be UPLOADING, not ACTIVE.
        assertEquals(ObjectStatus.UPLOADING, savedObject.getStatus());

        // Verify the upload session references this exact object.
        assertEquals(savedObject.getId(), session.getObjectId());

        // 2048 bytes / 1024-byte chunks = 2 expected parts.
        assertEquals(2, session.getTotalParts());

        assertEquals(UploadStatus.IN_PROGRESS, session.getStatus());

        // Verify that the initialization event was published.
        verify(applicationEventPublisher).publishEvent(any(Object.class));
    }

    @Test
    void shouldAcceptUploadExactlyAtConfiguredMaximum() {

        UUID ownerId = UUID.randomUUID();

        when(objectRepository.saveAndFlush(any(StoredObject.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        when(sessionRepository.saveAndFlush(any(UploadSession.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        UploadSession session = uploadSessionService.initializeUpload(
                "large-file.bin",
                "application/octet-stream",
                1_073_741_824L,
                ownerId
        );

        assertEquals(1_048_576, session.getTotalParts());

        verify(objectRepository).saveAndFlush(any(StoredObject.class));
        verify(sessionRepository).saveAndFlush(any(UploadSession.class));
    }

    @Test
    void shouldRejectUploadAboveConfiguredMaximumBeforePersisting() {

        assertThrows(
                com.stranger.application.exception.InvalidUploadException.class,
                () -> uploadSessionService.initializeUpload(
                        "oversized-file.bin",
                        "application/octet-stream",
                        1_073_741_825L,
                        UUID.randomUUID()
                )
        );

        verifyNoInteractions(
                objectRepository,
                sessionRepository,
                applicationEventPublisher
        );
    }

    @Test
    void shouldKeepOrdinaryObjectsInLocalStorageMode() {

        UUID ownerId = UUID.randomUUID();

        // Ordinary object construction is used by local uploads.
        StoredObject localObject = new StoredObject(
                "photo.jpg",
                "image/jpeg",
                5000L,
                ownerId
        );

        // Existing local-upload behavior must remain unchanged.
        assertEquals(StorageMode.LOCAL, localObject.getStorageMode());

        // New objects still begin in the UPLOADING state.
        assertEquals(ObjectStatus.UPLOADING, localObject.getStatus());
    }
}