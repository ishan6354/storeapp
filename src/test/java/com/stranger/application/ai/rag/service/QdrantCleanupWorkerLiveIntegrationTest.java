package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagPublishedVersion;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import com.stranger.application.ai.repository.AiJobRepository;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.ai.validation.DocumentIndexingValidator;

import com.stranger.application.domain.StoredObject;

import com.stranger.application.repository.StoredObjectRepository;

import com.stranger.application.ai.rag.service.DocumentIndexPublicationService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.web.client.RestClient;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Live integration test for the complete Qdrant cleanup workflow.
 *
 * Real components:
 * - PostgreSQL and Liquibase migrations.
 * - AiJobService and document index manifests.
 * - QdrantCleanupStateService.
 * - QdrantCleanupWorker.
 * - RagClient.
 * - Python RAG deletion endpoint.
 * - Redis terminal lifecycle fence.
 * - Qdrant vector deletion and retrieval.
 *
 * Enable explicitly using STOREAPP_RUN_LIVE_RAG_TESTS=true.
 */
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
        AiJobService.class,
        DocumentIndexPublicationService.class,
        AiJobLeaseHeartbeatService.class,
        DocumentIndexingValidator.class,
        QdrantCleanupStateService.class
})
@EnabledIfEnvironmentVariable(
        named = "STOREAPP_RUN_LIVE_RAG_TESTS",
        matches = "true"
)
class QdrantCleanupWorkerLiveIntegrationTest {

    // ============================================================
    // POSTGRESQL TEST CONTAINER
    // ============================================================

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_qdrant_worker_live_test")
                    .withUsername("test")
                    .withPassword("test");


    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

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
    // REAL DATABASE DEPENDENCIES
    // ============================================================

    @Autowired
    private AiJobRepository aiJobRepository;

    @Autowired
    private StoredObjectRepository storedObjectRepository;

    @Autowired
    private DocumentIndexVersionRepository indexVersionRepository;

    @Autowired
    private AiJobService aiJobService;

    @Autowired
    private QdrantCleanupStateService cleanupStateService;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    // ============================================================
    // DISPOSABLE TEST STATE
    // ============================================================

    private UUID ownerId;
    private UUID objectId;
    private UUID jobId;
    private UUID indexVersionId;

    private RagClient ragClient;

    private Path documentPath;


    // ============================================================
    // COMPLETE LIVE CLEANUP TEST
    // ============================================================

    @Test
    void shouldDeleteFailedVersionThroughRealWorkerAndFenceIt()
            throws Exception {

        // --------------------------------------------------------
        // STEP 1: CREATE A UNIQUE TEST USER
        // --------------------------------------------------------

        ownerId = UUID.randomUUID();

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
                ownerId,
                "rag-cleanup-live-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );


        // --------------------------------------------------------
        // STEP 2: CREATE DOCUMENT CONTENT AND CHECKSUM
        // --------------------------------------------------------

        String uniqueMarker =
                "STOREAPP_CLEANUP_LIVE_" + UUID.randomUUID();

        String documentText = """
                StoreApp Qdrant cleanup integration verification.

                Unique marker: %s.

                The Meridian Observatory maintains telescope
                maintenance records, equipment inspections,
                calibration reports, and engineering procedures.

                Its archive contains technical documentation
                describing component replacements, operational
                procedures, and equipment inspection history.

                This document verifies that StoreApp can remove
                vectors belonging to a failed indexing version.
                """.formatted(uniqueMarker);

        byte[] documentBytes =
                documentText.getBytes(StandardCharsets.UTF_8);

        String checksum = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(documentBytes)
        );


        // --------------------------------------------------------
        // STEP 3: CREATE A REAL ACTIVE STOREAPP OBJECT
        // --------------------------------------------------------

        StoredObject storedObject = new StoredObject(
                "qdrant-cleanup-live-test.txt",
                "text/plain",
                documentBytes.length,
                ownerId
        );

        storedObject.markActive(checksum);

        storedObject = storedObjectRepository.saveAndFlush(
                storedObject
        );

        objectId = storedObject.getId();


        // --------------------------------------------------------
        // STEP 4: CREATE THE REAL JOB AND INDEX MANIFEST
        // --------------------------------------------------------

        AiJob queuedJob = aiJobService.createJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                objectId,
                "{}"
        );

        jobId = queuedJob.getId();

        DocumentIndexVersion indexingManifest =
                indexVersionRepository.findByAiJobId(jobId)
                        .orElseThrow(() ->
                                new AssertionError(
                                        "Document indexing did not create a manifest."
                                )
                        );

        indexVersionId = indexingManifest.getId();

        assertEquals(
                DocumentIndexStatus.INDEXING,
                indexingManifest.getStatus()
        );

        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                indexingManifest.getQdrantCleanupStatus()
        );


        // --------------------------------------------------------
        // STEP 5: CONFIGURE THE REAL RAG CLIENT
        // --------------------------------------------------------

        String token = requiredEnvironmentVariable(
                "STOREAPP_RAG_SHARED_TOKEN"
        );

        String baseUrl = System.getenv("STOREAPP_RAG_BASE_URL");

        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "http://localhost:8001";
        }

        ragClient = new RagClient(
                RestClient.builder(),
                baseUrl,
                token
        );


        // --------------------------------------------------------
        // STEP 6: CREATE A REAL DOCUMENT FILE
        // --------------------------------------------------------

        documentPath = Files.createTempFile(
                "storeapp-qdrant-cleanup-live-",
                ".txt"
        );

        Files.write(
                documentPath,
                documentBytes
        );


        // --------------------------------------------------------
        // STEP 7: INDEX THE DOCUMENT THROUGH PYTHON AND QDRANT
        // --------------------------------------------------------

        /*
         * This is a real HTTP request.
         *
         * Python parses the document, generates embeddings,
         * and stores its vectors in the real Qdrant collection.
         */

        assertNotNull(
                ragClient.indexDocument(
                        documentPath,
                        "qdrant-cleanup-live-test.txt",
                        ownerId,
                        objectId,
                        jobId,
                        indexVersionId,
                        1,
                        checksum,
                        documentBytes.length
                )
        );


        // --------------------------------------------------------
        // STEP 8: VERIFY THE VECTORS EXIST BEFORE CLEANUP
        // --------------------------------------------------------

        RagRetrievalResponse beforeCleanup =
                ragClient.retrieve(
                        ownerId,
                        "What maintenance records does the Meridian "
                                + "Observatory maintain? " + uniqueMarker,
                        List.of(
                                new RagPublishedVersion(
                                        indexVersionId,
                                        1
                                )
                        ),
                        List.of(objectId),
                        5,
                        "document"
                );

        assertFalse(
                beforeCleanup.results().isEmpty(),
                "The indexed document must be retrievable before cleanup."
        );


        // --------------------------------------------------------
        // STEP 9: MARK THE MANIFEST FAILED
        // --------------------------------------------------------

        /*
         * This transition schedules durable Qdrant cleanup.
         * It must not directly delete vectors.
         */

        indexingManifest.markFailed(
                "LIVE_CLEANUP_TEST",
                "Disposable live cleanup integration test."
        );

        indexVersionRepository.saveAndFlush(
                indexingManifest
        );

        DocumentIndexVersion failedManifest =
                indexVersionRepository.findById(indexVersionId)
                        .orElseThrow();

        assertEquals(
                DocumentIndexStatus.FAILED,
                failedManifest.getStatus()
        );

        assertEquals(
                QdrantCleanupStatus.PENDING,
                failedManifest.getQdrantCleanupStatus()
        );


        // --------------------------------------------------------
        // STEP 10: CREATE THE REAL CLEANUP WORKER
        // --------------------------------------------------------

        /*
         * Production scheduling stays disabled.
         *
         * We invoke the actual worker directly so this test
         * controls exactly when the cleanup task is processed.
         */

        QdrantCleanupWorker worker =
                new QdrantCleanupWorker(
                        cleanupStateService,
                        ragClient,
                        1,
                        120,
                        1,
                        30
                );


        // --------------------------------------------------------
        // STEP 11: PROCESS THE REAL CLEANUP TASK
        // --------------------------------------------------------

        /*
         * The worker:
         *
         * 1. Claims the PostgreSQL cleanup task.
         * 2. Obtains a durable cleanup lease.
         * 3. Calls the real Python deletion endpoint.
         * 4. Python establishes the Redis terminal fence.
         * 5. Python deletes the version's Qdrant vectors.
         * 6. The worker records COMPLETED in PostgreSQL.
         */

        worker.processAvailableTasks();


        // --------------------------------------------------------
        // STEP 12: VERIFY POSTGRESQL CLEANUP STATE
        // --------------------------------------------------------

        DocumentIndexVersion cleanedManifest =
                indexVersionRepository.findById(indexVersionId)
                        .orElseThrow();

        assertEquals(
                DocumentIndexStatus.FAILED,
                cleanedManifest.getStatus(),
                "Cleanup must not change the original manifest status."
        );

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                cleanedManifest.getQdrantCleanupStatus(),
                "The real worker must complete the PostgreSQL cleanup task."
        );

        assertEquals(
                1,
                cleanedManifest.getQdrantCleanupAttemptCount()
        );

        assertNull(
                cleanedManifest.getQdrantCleanupLeaseToken()
        );

        assertNull(
                cleanedManifest.getQdrantCleanupLeaseUntil()
        );


        // --------------------------------------------------------
        // STEP 13: VERIFY VECTORS ARE NO LONGER RETRIEVABLE
        // --------------------------------------------------------

        /*
         * Use a different query to avoid accidentally receiving
         * a previously cached retrieval response.
         */

        RagRetrievalResponse afterCleanup =
                ragClient.retrieve(
                        ownerId,
                        "VERIFY_EMPTY_AFTER_DELETE_"
                                + UUID.randomUUID(),
                        List.of(
                                new RagPublishedVersion(
                                        indexVersionId,
                                        1
                                )
                        ),
                        List.of(objectId),
                        5,
                        "document"
                );

        assertTrue(
                afterCleanup.results().isEmpty(),
                "No vectors from the deleted version should remain retrievable."
        );


        // --------------------------------------------------------
        // STEP 14: VERIFY THE REDIS TERMINAL FENCE
        // --------------------------------------------------------

        /*
         * Attempt to index the exact same version and attempt again.
         *
         * The Python lifecycle coordinator must reject it because
         * the cleanup endpoint already established the terminal fence.
         *
         * RagClient wraps HTTP errors as IllegalStateException.
         */

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.indexDocument(
                        documentPath,
                        "qdrant-cleanup-live-test.txt",
                        ownerId,
                        objectId,
                        jobId,
                        indexVersionId,
                        1,
                        checksum,
                        documentBytes.length
                ),
                "A terminally cleaned indexing version must not be indexed again."
        );
    }


    // ============================================================
    // TEST DATA CLEANUP
    // ============================================================

    @AfterEach
    void cleanup() throws Exception {

        try {

            /*
             * Idempotently establish the terminal fence and remove
             * any remaining vectors belonging to this test version.
             *
             * This also handles failures occurring before the worker
             * reaches its deletion step.
             */

            if (ragClient != null
                    && ownerId != null
                    && objectId != null
                    && indexVersionId != null) {

                ragClient.deleteIndexVersion(
                        ownerId,
                        objectId,
                        indexVersionId,
                        "document"
                );
            }

        } finally {

            /*
             * Remove PostgreSQL fixtures in foreign-key order.
             */

            if (ownerId != null) {

                jdbcTemplate.update(
                        "DELETE FROM document_index_versions WHERE owner_id = ?",
                        ownerId
                );

                jdbcTemplate.update(
                        "DELETE FROM ai_jobs WHERE owner_id = ?",
                        ownerId
                );

                jdbcTemplate.update(
                        "DELETE FROM objects WHERE owner_id = ?",
                        ownerId
                );

                jdbcTemplate.update(
                        "DELETE FROM users WHERE id = ?",
                        ownerId
                );
            }

            if (documentPath != null) {
                Files.deleteIfExists(documentPath);
            }
        }
    }


    // ============================================================
    // ENVIRONMENT VALIDATION
    // ============================================================

    private static String requiredEnvironmentVariable(String name) {

        String value = System.getenv(name);

        assertNotNull(value, name + " must be configured.");
        assertFalse(value.isBlank(), name + " cannot be empty.");

        return value;
    }
}