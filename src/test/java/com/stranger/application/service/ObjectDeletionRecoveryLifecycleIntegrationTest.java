package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataCacheService;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.storage.StorageNodeClient;
import com.stranger.application.worker.ObjectDeletionRecoveryWorker;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Use the real database-backed deletion coordinator.
@Import(ObjectDeletionCoordinatorService.class)

// Each production service operation must control its own transaction.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ObjectDeletionRecoveryLifecycleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String NODE_TOKEN =
            "integration-test-node-token";

    private static final String NODE_1 = "storage-node-1";
    private static final String NODE_2 = "storage-node-2";

    private static final String OBJECT_PATH =
            "/internal/v1/objects/";


    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private ObjectDeletionCoordinatorService deletionCoordinatorService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RagObjectDeletionService ragObjectDeletionService;


    // =========================================================
    // SIMULATED STORAGE NODES
    // =========================================================

    // Node 1 initially fails deletion requests.
    private final AtomicBoolean nodeOneAvailable =
            new AtomicBoolean(false);

    // Node 2 is initially available.
    private final AtomicBoolean nodeTwoAvailable =
            new AtomicBoolean(true);

    // Record the number of requests received by each node.
    private final AtomicInteger nodeOneRequests =
            new AtomicInteger();

    private final AtomicInteger nodeTwoRequests =
            new AtomicInteger();

    // Track whether each node has successfully processed deletion.
    private final AtomicBoolean nodeOneDeleted =
            new AtomicBoolean(false);

    private final AtomicBoolean nodeTwoDeleted =
            new AtomicBoolean(false);

    private HttpServer nodeOneServer;
    private HttpServer nodeTwoServer;


    // =========================================================
    // PRODUCTION SERVICES
    // =========================================================

    private DeletionLeaseHeartbeatService heartbeatService;

    private ObjectService objectService;

    private ObjectDeletionRecoveryWorker recoveryWorker;


    // =========================================================
    // POSTGRESQL CONFIGURATION
    // =========================================================

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        registry.add(
                "storeapp.deletion.lease-minutes",
                () -> 30
        );
    }


    // =========================================================
    // TEST INITIALIZATION
    // =========================================================

    @BeforeEach
    void setUp() throws IOException {

        // Start both simulated storage-node HTTP servers.
        nodeOneServer = startNodeServer(
                nodeOneAvailable,
                nodeOneRequests,
                nodeOneDeleted
        );

        nodeTwoServer = startNodeServer(
                nodeTwoAvailable,
                nodeTwoRequests,
                nodeTwoDeleted
        );

        // Configure the real StoreApp storage-node client.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        NODE_1,
                                        baseUrl(nodeOneServer)
                                ),
                                new StorageNodeProperties.Node(
                                        NODE_2,
                                        baseUrl(nodeTwoServer)
                                )
                        ),
                        2
                );

        StorageNodeClient storageNodeClient =
                new StorageNodeClient(
                        RestClient.builder(),
                        NODE_TOKEN
                );

        // Use the actual distributed deletion implementation.
        DistributedObjectDeletionService distributedDeletionService =
                new DistributedObjectDeletionService(
                        nodeProperties,
                        storageNodeClient
                );

        // Use the actual deletion heartbeat and coordinator.
        heartbeatService =
                new DeletionLeaseHeartbeatService(
                        deletionCoordinatorService
                );

        /*
         * This test completes in much less than one hour.
         * A long renewal interval prevents a scheduled renewal
         * from interfering with this short test.
         */
        ReflectionTestUtils.setField(
                heartbeatService,
                "renewalIntervalSeconds",
                3600L
        );

        /*
         * ObjectService requires several other services for
         * uploads and downloads. Those operations are not used here.
         *
         * The deletion-related dependencies remain real:
         *
         * - StoredObjectRepository
         * - ObjectDeletionCoordinatorService
         * - DeletionLeaseHeartbeatService
         * - DistributedObjectDeletionService
         */
        // Configure the same Spring-managed mock injected into the
        // real ObjectDeletionCoordinatorService.
        org.mockito.Mockito.when(
                ragObjectDeletionService.prepareForObjectDeletion(
                        org.mockito.ArgumentMatchers.any(java.util.UUID.class),
                        org.mockito.ArgumentMatchers.any(java.util.UUID.class)
                )
        ).thenReturn(true);

        org.mockito.Mockito.when(
                ragObjectDeletionService.deleteManifestsAfterCleanup(
                        org.mockito.ArgumentMatchers.any(java.util.UUID.class),
                        org.mockito.ArgumentMatchers.any(java.util.UUID.class)
                )
        ).thenReturn(true);

        objectService = new ObjectService(

                objectRepository,
                mock(LocalObjectStorageService.class),
                mock(DistributedObjectDownloadService.class),
                mock(ObjectMetadataCacheService.class),
                mock(ChunkAvailabilityService.class),
                distributedDeletionService,
                deletionCoordinatorService,
                heartbeatService,
                mock(StoreAppMetrics.class),
                ragObjectDeletionService,
                new UploadSizeValidator(1073741824L),
                mock(AiJobService.class),
                mock(LocalObjectUploadCompletionService.class)
        );


        // Construct the actual recovery worker.
        recoveryWorker =
                new ObjectDeletionRecoveryWorker(
                        objectRepository,
                        objectService
                );

        // Set the same batch-size property injected by Spring in production.
        ReflectionTestUtils.setField(
                recoveryWorker,
                "batchSize",
                10
        );
    }


    // =========================================================
    // TEST CLEANUP
    // =========================================================

    @AfterEach
    void tearDown() {

        if (heartbeatService != null) {
            heartbeatService.shutdown();
        }

        if (nodeOneServer != null) {
            nodeOneServer.stop(0);
        }

        if (nodeTwoServer != null) {
            nodeTwoServer.stop(0);
        }
    }


    // =========================================================
    // MAIN RECOVERY LIFECYCLE TEST
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldRecoverDeletionAfterStorageNodeOutage()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        // -----------------------------------------------------
        // 1. CREATE AN ABANDONED DELETION
        // -----------------------------------------------------

        insertDeletingObject(objectId);

        assertEquals(
                1,
                countObject(objectId),
                "The object should initially exist."
        );

        assertEquals(
                "DELETING",
                findObjectStatus(objectId)
        );


        // -----------------------------------------------------
        // 2. FIRST RECOVERY ATTEMPT
        // -----------------------------------------------------

        /*
         * Node 1 is unavailable.
         * Node 2 remains available.
         *
         * The recovery worker should process the object,
         * acquire a deletion lease and attempt both nodes.
         */
        recoveryWorker.recoverAbandonedDeletions();


        // -----------------------------------------------------
        // 3. VERIFY PARTIAL PHYSICAL DELETION
        // -----------------------------------------------------

        assertEquals(
                1,
                nodeOneRequests.get(),
                "Node 1 should receive the first deletion request."
        );

        assertEquals(
                1,
                nodeTwoRequests.get(),
                "Node 2 should still receive its deletion request."
        );

        assertFalse(
                nodeOneDeleted.get(),
                "Node 1 has not successfully processed deletion."
        );

        assertTrue(
                nodeTwoDeleted.get(),
                "Node 2 should successfully process deletion."
        );


        // -----------------------------------------------------
        // 4. VERIFY POSTGRESQL PRESERVES PENDING DELETION
        // -----------------------------------------------------

        assertEquals(
                1,
                countObject(objectId),
                "PostgreSQL metadata must remain while one node fails."
        );

        assertEquals(
                "DELETING",
                findObjectStatus(objectId),
                "The object must remain DELETING."
        );

        assertEquals(
                0,
                countActiveDeletionLeases(objectId),
                "The failed attempt must release its deletion lease."
        );


        // -----------------------------------------------------
        // 5. SIMULATE NODE 1 RECOVERY
        // -----------------------------------------------------

        nodeOneAvailable.set(true);


        // -----------------------------------------------------
        // 6. SECOND RECOVERY ATTEMPT
        // -----------------------------------------------------

        /*
         * The object is still DELETING.
         *
         * Its previous lease is no longer active.
         * The recovery worker should select it again.
         *
         * Both storage nodes should now process deletion successfully.
         */
        recoveryWorker.recoverAbandonedDeletions();


        // -----------------------------------------------------
        // 7. VERIFY BOTH NODES PROCESSED DELETION
        // -----------------------------------------------------

        assertEquals(
                2,
                nodeOneRequests.get(),
                "Node 1 should receive the second deletion request."
        );

        assertEquals(
                2,
                nodeTwoRequests.get(),
                "Node 2 should also receive the second deletion request."
        );

        assertTrue(
                nodeOneDeleted.get(),
                "Node 1 should successfully process deletion after recovery."
        );

        assertTrue(
                nodeTwoDeleted.get(),
                "Node 2 should continue to process deletion successfully."
        );


        // -----------------------------------------------------
        // 8. VERIFY FINAL POSTGRESQL STATE
        // -----------------------------------------------------

        assertEquals(
                0,
                countObject(objectId),
                "PostgreSQL metadata should be removed after physical deletion."
        );

        System.out.println(
                "Deletion recovery lifecycle passed for object: "
                        + objectId
        );
    }


    // =========================================================
    // DATABASE FIXTURE
    // =========================================================

    private void insertDeletingObject(UUID objectId) {

        UUID ownerId = UUID.randomUUID();

        // Create a valid user for the object ownership foreign key.
        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash
                )
                VALUES (?, ?, ?)
                """,
                ownerId,
                "deletion-recovery-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );

        // Create the abandoned distributed object with a valid owner.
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
                    ?, ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?
                )
                """,
                objectId,
                ownerId,
                "recovery-lifecycle-test.txt",
                100L,
                "DELETING",
                "DISTRIBUTED"
        );
    }


    // =========================================================
    // DATABASE VERIFICATION
    // =========================================================

    private int countObject(UUID objectId) {

        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM objects
                WHERE id = ?
                """,
                Integer.class,
                objectId
        );

        return count == null ? 0 : count;
    }


    private String findObjectStatus(UUID objectId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT status
                FROM objects
                WHERE id = ?
                """,
                String.class,
                objectId
        );
    }


    private int countActiveDeletionLeases(UUID objectId) {

        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM objects
                WHERE id = ?
                  AND deletion_lease_token IS NOT NULL
                  AND deletion_lease_until > CURRENT_TIMESTAMP
                """,
                Integer.class,
                objectId
        );

        return count == null ? 0 : count;
    }


    // =========================================================
    // SIMULATED STORAGE-NODE HTTP SERVER
    // =========================================================

    private HttpServer startNodeServer(
            AtomicBoolean available,
            AtomicInteger requestCount,
            AtomicBoolean deleted
    ) throws IOException {

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0),
                0
        );

        server.createContext(
                "/internal/v1/objects",
                exchange -> handleDeletionRequest(
                        exchange,
                        available,
                        requestCount,
                        deleted
                )
        );

        server.start();

        return server;
    }


    private void handleDeletionRequest(
            HttpExchange exchange,
            AtomicBoolean available,
            AtomicInteger requestCount,
            AtomicBoolean deleted
    ) throws IOException {

        requestCount.incrementAndGet();

        int responseStatus;

        try {

            // The production client must use DELETE.
            if (!"DELETE".equals(exchange.getRequestMethod())) {

                responseStatus = 405;

            } else if (!available.get()) {

                // Simulate an unavailable storage node.
                responseStatus = 503;

            } else {

                // Simulate successful physical deletion.
                deleted.set(true);

                responseStatus = 204;
            }

            exchange.sendResponseHeaders(responseStatus, -1);

        } finally {

            exchange.close();
        }
    }


    // =========================================================
    // URL HELPER
    // =========================================================

    private String baseUrl(HttpServer server) {

        return "http://127.0.0.1:"
                + server.getAddress().getPort();
    }
}