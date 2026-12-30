package com.stranger.application.ai.worker;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagPublishedVersion;
import com.stranger.application.ai.rag.client.RagRetrievedChunk;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.rag.service.DocumentIndexPublicationService;

import com.stranger.application.ai.repository.AiJobRepository;

import com.stranger.application.ai.service.AiJobLeaseHeartbeatService;
import com.stranger.application.ai.service.AiJobService;

import com.stranger.application.ai.validation.DocumentIndexingValidator;

import com.stranger.application.domain.StoredObject;

import com.stranger.application.repository.StoredObjectRepository;

import com.stranger.application.service.ObjectService;
import com.stranger.application.service.records.ObjectDownload;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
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
import java.security.MessageDigest;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/**
 * Live integration test for the complete StoreApp RAG indexing path.
 *
 * Real components:
 * - PostgreSQL repositories and Liquibase migrations.
 * - AiJobService.
 * - DocumentIndexPublicationService.
 * - AiJobLeaseHeartbeatService.
 * - RagDocumentIndexingWorker.
 * - RagClient.
 * - Python RAG service.
 * - OpenAI embeddings.
 * - Qdrant.
 *
 * Only ObjectService.download() is mocked.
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
        DocumentIndexingValidator.class
})
@EnabledIfEnvironmentVariable(
        named = "STOREAPP_RUN_LIVE_RAG_TESTS",
        matches = "true"
)
class RagDocumentIndexingWorkerLiveIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_rag_worker_test")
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


    // ------------------------------------------------------------
    // REAL DATABASE AND SERVICE DEPENDENCIES
    // ------------------------------------------------------------

    @Autowired
    private AiJobRepository aiJobRepository;

    @Autowired
    private StoredObjectRepository storedObjectRepository;

    @Autowired
    private DocumentIndexVersionRepository indexVersionRepository;

    @Autowired
    private AiJobService aiJobService;

    /*
     * This must be the Spring-managed transactional proxy.
     */
    @Autowired
    private DocumentIndexPublicationService publicationService;

    @Autowired
    private AiJobLeaseHeartbeatService heartbeatService;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    // ------------------------------------------------------------
    // DISPOSABLE TEST STATE
    // ------------------------------------------------------------

    private UUID ownerId;
    private UUID objectId;
    private UUID jobId;
    private UUID indexVersionId;

    private RagClient ragClient;

    private int expectedCleanupPointCount = -1;


    // ============================================================
    // COMPLETE WORKER AND PUBLICATION TEST
    // ============================================================

    @Test
    void shouldIndexDocumentAndPublishItThroughRealWorker()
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
                "rag-worker-live-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );


        // --------------------------------------------------------
        // STEP 2: CREATE DOCUMENT CONTENT AND CHECKSUM
        // --------------------------------------------------------

        String uniqueMarker =
                "STOREAPP_WORKER_LIVE_" + UUID.randomUUID();

        String documentText = """
                StoreApp document indexing verification.

                Unique marker: %s.

                The Starling Observatory maintains telescope
                maintenance records and calibration reports.

                Its document archive contains equipment inspections,
                component replacements, operational procedures,
                and observations recorded by its engineering team.

                This document verifies the complete StoreApp
                Java worker and RAG publication workflow.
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
                "worker-live-test.txt",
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
        // STEP 4: CREATE JOB AND MANIFEST THROUGH REAL SERVICE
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
                                        "Job creation did not create its RAG manifest."
                                )
                        );

        indexVersionId = indexingManifest.getId();

        assertEquals(
                AiJobStatus.QUEUED,
                queuedJob.getStatus()
        );

        assertEquals(
                DocumentIndexStatus.INDEXING,
                indexingManifest.getStatus()
        );

        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                indexingManifest.getQdrantCleanupStatus()
        );


        // --------------------------------------------------------
        // STEP 5: CONFIGURE THE REAL RAG HTTP CLIENT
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
        // STEP 6: MOCK ONLY THE OBJECT DOWNLOAD BOUNDARY
        // --------------------------------------------------------

        ObjectService objectService = mock(ObjectService.class);

        when(objectService.download(objectId, ownerId))
                .thenReturn(
                        new ObjectDownload(
                                storedObject,
                                new ByteArrayResource(documentBytes)
                        )
                );


        // --------------------------------------------------------
        // STEP 7: CREATE THE REAL WORKER
        // --------------------------------------------------------

        RagDocumentIndexingWorker worker =
                new RagDocumentIndexingWorker(
                        aiJobService,
                        objectService,
                        ragClient,
                        indexVersionRepository,
                        publicationService,
                        heartbeatService
                );


        // --------------------------------------------------------
        // STEP 8: PROCESS THE REAL QUEUED JOB
        // --------------------------------------------------------

        /*
         * The worker claims the PostgreSQL job, downloads the
         * document, calls Python, and publishes the manifest.
         *
         * Processing exceptions are handled internally by the
         * worker. The database assertions below verify success.
         */
        worker.processNextJob();


        // --------------------------------------------------------
        // STEP 9: VERIFY THE POSTGRESQL AI JOB
        // --------------------------------------------------------

        AiJob completedJob = aiJobRepository.findById(jobId)
                .orElseThrow(() ->
                        new AssertionError("AI job was not found.")
                );

        assertEquals(
                AiJobStatus.COMPLETED,
                completedJob.getStatus(),
                "The worker must complete the AI job."
        );

        assertEquals(1, completedJob.getAttemptCount());
        assertEquals(100, completedJob.getProgressPercent());

        assertNotNull(completedJob.getCompletedAt());
        assertNull(completedJob.getLeaseToken());
        assertNull(completedJob.getLeaseExpiresAt());
        assertNotNull(completedJob.getResultPayload());

        assertTrue(
                completedJob.getResultPayload()
                        .contains(indexVersionId.toString())
        );


        // --------------------------------------------------------
        // STEP 10: VERIFY THE POSTGRESQL MANIFEST
        // --------------------------------------------------------

        DocumentIndexVersion publishedManifest =
                indexVersionRepository.findByAiJobId(jobId)
                        .orElseThrow(() ->
                                new AssertionError("RAG manifest was not found.")
                        );

        assertEquals(
                DocumentIndexStatus.PUBLISHED,
                publishedManifest.getStatus()
        );

        assertEquals(
                1,
                publishedManifest.getPublishedAttemptNumber()
        );

        assertTrue(
                publishedManifest.getChunkCount() > 0
        );

        assertNotNull(publishedManifest.getPublishedAt());

        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                publishedManifest.getQdrantCleanupStatus()
        );

        assertEquals(
                checksum,
                publishedManifest.getDocumentChecksum()
        );

        expectedCleanupPointCount =
                publishedManifest.getChunkCount();


        // --------------------------------------------------------
        // STEP 11: VERIFY RETRIEVAL USING THE PUBLISHED VERSION
        // --------------------------------------------------------

        RagRetrievalResponse retrievalResponse =
                ragClient.retrieve(
                        ownerId,
                        "What records does the Starling Observatory "
                                + "maintain? " + uniqueMarker,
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
                retrievalResponse.results().isEmpty(),
                "The published document must be retrievable from Qdrant."
        );

        RagRetrievedChunk retrievedChunk =
                retrievalResponse.results().get(0);

        assertEquals(ownerId, retrievedChunk.ownerId());
        assertEquals(objectId, retrievedChunk.objectId());
        assertEquals(indexVersionId, retrievedChunk.indexVersionId());
        assertEquals(1, retrievedChunk.attemptNumber());
        assertEquals(checksum, retrievedChunk.documentChecksum());

        assertTrue(
                retrievedChunk.text().contains(uniqueMarker),
                "Retrieved content must contain the unique document marker."
        );
    }


    // ============================================================
    // TEST DATA CLEANUP
    // ============================================================

    @AfterEach
    void cleanup() {

        try {

            /*
             * Establish the Python terminal fence and remove only
             * this test's disposable Qdrant version.
             */
            if (ragClient != null
                    && ownerId != null
                    && objectId != null
                    && indexVersionId != null) {

                int deletedPoints = ragClient.deleteIndexVersion(
                        ownerId,
                        objectId,
                        indexVersionId,
                        "document"
                );

                if (expectedCleanupPointCount >= 0) {

                    assertEquals(
                            expectedCleanupPointCount,
                            deletedPoints,
                            "All test vectors must be deleted."
                    );
                }
            }

        } finally {

            /*
             * Delete PostgreSQL fixtures in foreign-key order.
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
        }
    }


    private static String requiredEnvironmentVariable(String name) {

        String value = System.getenv(name);

        assertNotNull(value, name + " must be configured.");
        assertFalse(value.isBlank(), name + " cannot be empty.");

        return value;
    }
}