package com.stranger.application.ai.rag.repository;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.domain.ObjectStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;


@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class DocumentIndexVersionRepositoryRetrievalIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired
    private DocumentIndexVersionRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ============================================================
    // DATABASE CONFIGURATION
    // ============================================================

    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {

        registry.add(
                "spring.datasource.url",
                POSTGRES::getJdbcUrl
        );

        registry.add(
                "spring.datasource.username",
                POSTGRES::getUsername
        );

        registry.add(
                "spring.datasource.password",
                POSTGRES::getPassword
        );

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    // ============================================================
    // TEST 1: OWNER, OBJECT STATUS AND MANIFEST STATUS FILTERING
    // ============================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldReturnOnlyPublishedVersionsForActiveOwnedObjects() {

        UUID ownerId = insertUser();
        UUID anotherOwnerId = insertUser();

        // An active object with a published document version.
        UUID activeDocumentObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        DocumentIndexVersion activeDocumentVersion =
                insertVersion(
                        ownerId,
                        activeDocumentObject,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED
                );

        // An active object with a published image version.
        UUID activeImageObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        DocumentIndexVersion activeImageVersion =
                insertVersion(
                        ownerId,
                        activeImageObject,
                        DocumentSourceType.IMAGE,
                        DocumentIndexStatus.PUBLISHED
                );

        // A deleting object must not be searchable.
        UUID deletingObject = insertObject(
                ownerId,
                ObjectStatus.DELETING
        );

        insertVersion(
                ownerId,
                deletingObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        // A failed object must not be searchable.
        UUID failedObject = insertObject(
                ownerId,
                ObjectStatus.FAILED
        );

        insertVersion(
                ownerId,
                failedObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        // Another owner's object and manifest must not be returned.
        UUID anotherOwnersObject = insertObject(
                anotherOwnerId,
                ObjectStatus.ACTIVE
        );

        insertVersion(
                anotherOwnerId,
                anotherOwnersObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        // Even if manifest ownership matches the requested owner,
        // the associated object's actual owner must also match.
        insertVersion(
                ownerId,
                anotherOwnersObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        // Non-published manifest statuses must be excluded.
        UUID supersededObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        insertVersion(
                ownerId,
                supersededObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.SUPERSEDED
        );

        UUID indexingObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        insertVersion(
                ownerId,
                indexingObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.INDEXING
        );

        UUID failedManifestObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        insertVersion(
                ownerId,
                failedManifestObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.FAILED
        );

        // Execute the actual PostgreSQL-backed repository query.
        List<DocumentIndexVersion> results =
                repository.findAllPublishedForActiveObjects(
                        ownerId,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );

        Set<UUID> returnedIds = results.stream()
                .map(DocumentIndexVersion::getId)
                .collect(Collectors.toSet());

        assertEquals(
                Set.of(
                        activeDocumentVersion.getId(),
                        activeImageVersion.getId()
                ),
                returnedIds,
                "Only published versions belonging to the owner's "
                        + "ACTIVE objects should be returned."
        );
    }

    // ============================================================
    // TEST 2: SOURCE TYPE FILTERING
    // ============================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldFilterPublishedVersionsBySourceType() {

        UUID ownerId = insertUser();

        UUID objectId = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        DocumentIndexVersion documentVersion =
                insertVersion(
                        ownerId,
                        objectId,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED
                );

        insertVersion(
                ownerId,
                objectId,
                DocumentSourceType.IMAGE,
                DocumentIndexStatus.PUBLISHED
        );

        List<DocumentIndexVersion> results =
                repository.findAllPublishedForActiveObjectsBySourceType(
                        ownerId,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );

        assertEquals(
                1,
                results.size()
        );

        assertEquals(
                documentVersion.getId(),
                results.get(0).getId()
        );
    }

    // ============================================================
    // TEST 3: OBJECT ID FILTERING
    // ============================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldFilterPublishedVersionsByObjectIds() {

        UUID ownerId = insertUser();

        UUID selectedObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        UUID unselectedObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        DocumentIndexVersion selectedVersion =
                insertVersion(
                        ownerId,
                        selectedObject,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED
                );

        insertVersion(
                ownerId,
                unselectedObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        List<DocumentIndexVersion> results =
                repository.findAllPublishedForActiveObjectsByObjectIds(
                        ownerId,
                        List.of(selectedObject),
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );

        assertEquals(
                1,
                results.size()
        );

        assertEquals(
                selectedVersion.getId(),
                results.get(0).getId()
        );
    }

    // ============================================================
    // TEST 4: OBJECT ID + SOURCE TYPE FILTERING
    // ============================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldFilterByObjectIdsAndSourceTypeTogether() {

        UUID ownerId = insertUser();

        UUID selectedObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        UUID unselectedObject = insertObject(
                ownerId,
                ObjectStatus.ACTIVE
        );

        DocumentIndexVersion expectedVersion =
                insertVersion(
                        ownerId,
                        selectedObject,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED
                );

        insertVersion(
                ownerId,
                selectedObject,
                DocumentSourceType.IMAGE,
                DocumentIndexStatus.PUBLISHED
        );

        insertVersion(
                ownerId,
                unselectedObject,
                DocumentSourceType.DOCUMENT,
                DocumentIndexStatus.PUBLISHED
        );

        List<DocumentIndexVersion> results =
                repository
                        .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                                ownerId,
                                List.of(selectedObject),
                                DocumentSourceType.DOCUMENT,
                                DocumentIndexStatus.PUBLISHED,
                                ObjectStatus.ACTIVE
                        );

        assertEquals(
                1,
                results.size()
        );

        assertEquals(
                expectedVersion.getId(),
                results.get(0).getId()
        );
    }

    // ============================================================
    // DATABASE FIXTURES
    // ============================================================

    private UUID insertUser() {

        UUID userId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash,
                    role,
                    enabled
                )
                VALUES (?, ?, ?, 'USER', TRUE)
                """,
                userId,
                "rag-retrieval-" + UUID.randomUUID()
                        + "@example.test",
                "integration-test-password-hash"
        );

        return userId;
    }

    private UUID insertObject(
            UUID ownerId,
            ObjectStatus status
    ) {

        UUID objectId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO objects (
                    id,
                    owner_id,
                    original_filename,
                    size_bytes,
                    status,
                    created_at,
                    updated_at,
                    storage_mode
                )
                VALUES (
                    ?, ?, ?, ?,
                    ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    'LOCAL'
                )
                """,
                objectId,
                ownerId,
                "retrieval-test-document.pdf",
                1024L,
                status.name()
        );

        return objectId;
    }

    private DocumentIndexVersion insertVersion(
            UUID ownerId,
            UUID objectId,
            DocumentSourceType sourceType,
            DocumentIndexStatus status
    ) {

        UUID jobId = UUID.randomUUID();

        // The manifest requires a valid AI job foreign key.
        jdbcTemplate.update(
                """
                INSERT INTO ai_jobs (
                    id,
                    owner_id,
                    job_type,
                    status,
                    input_object_id
                )
                VALUES (
                    ?, ?, 'DOCUMENT_INDEXING',
                    'QUEUED', ?
                )
                """,
                jobId,
                ownerId,
                objectId
        );

        UUID versionId = UUID.randomUUID();

        boolean publicationRecorded =
                status == DocumentIndexStatus.PUBLISHED
                        || status == DocumentIndexStatus.SUPERSEDED;

        int chunkCount = publicationRecorded ? 1 : 0;
        Integer publishedAttemptNumber = publicationRecorded ? 1 : null;

        // The migration requires publication timestamps and
        // positive chunk counts only for PUBLISHED/SUPERSEDED.
        jdbcTemplate.update(
                """
                INSERT INTO document_index_versions (
                    id,
                    owner_id,
                    object_id,
                    ai_job_id,
                    document_checksum,
                    source_type,
                    status,
                    chunk_count,
                    published_attempt_number,
                    published_at,
                    created_at,
                    updated_at
                )
                VALUES (
                    ?, ?, ?, ?, ?,
                    ?, ?, ?, ?,
                    CASE
                        WHEN ? THEN CURRENT_TIMESTAMP
                        ELSE NULL
                    END,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                versionId,
                ownerId,
                objectId,
                jobId,
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                sourceType.name(),
                status.name(),
                chunkCount,
                publishedAttemptNumber,
                publicationRecorded
        );

        return repository.findById(versionId)
                .orElseThrow(
                        () -> new AssertionError(
                                "Inserted indexing version was not found."
                        )
                );
    }
}