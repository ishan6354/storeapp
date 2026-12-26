package com.stranger.application.service;

import com.stranger.application.api.dto.response.StoredChunkResponse;

import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;

import com.stranger.application.storage.StorageNodeClient;

import com.stranger.application.metrics.StoreAppMetrics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;

import java.nio.charset.StandardCharsets;

import java.security.MessageDigest;

import java.sql.Timestamp;

import java.time.Duration;
import java.time.Instant;

import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Load the real PostgreSQL-backed metadata service.
@Import(DistributedChunkMetadataService.class)

// Each database operation must commit independently.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ReplicaRepairAfterCrashIntegrationTest {

    // =========================================================
    // POSTGRESQL
    // =========================================================

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");


    // =========================================================
    // STORAGE-NODE CONFIGURATION
    // =========================================================

    private static final StorageNodeProperties.Node NODE_1 =
            new StorageNodeProperties.Node(
                    "storage-node-1",
                    "http://localhost:8081"
            );

    private static final StorageNodeProperties.Node NODE_2 =
            new StorageNodeProperties.Node(
                    "storage-node-2",
                    "http://localhost:8082"
            );

    private static final StorageNodeProperties.Node NODE_3 =
            new StorageNodeProperties.Node(
                    "storage-node-3",
                    "http://localhost:8083"
            );

    private static final int REPLICATION_FACTOR = 2;

    private static final int CHUNK_NUMBER = 1;

    private static final Set<String> HEALTHY_NODE_IDS =
            Set.of(
                    NODE_1.id(),
                    NODE_2.id(),
                    NODE_3.id()
            );


    // =========================================================
    // CHUNK CONTENT
    // =========================================================

    private static final byte[] CHUNK_DATA =
            "StoreApp replica repair crash recovery test data."
                    .getBytes(StandardCharsets.UTF_8);

    private static final String CHUNK_CHECKSUM =
            calculateChecksum(CHUNK_DATA);


    // =========================================================
    // REAL DATABASE DEPENDENCIES
    // =========================================================

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private ObjectChunkReplicaRepository replicaRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    // =========================================================
    // REPAIR SERVICE DEPENDENCIES
    // =========================================================

    private StorageNodeClient storageNodeClient;

    private StorageNodeHealthMonitor healthMonitor;

    private ChunkPlacementService placementService;

    private StoreAppMetrics storeAppMetrics;

    private StorageNodeProperties nodeProperties;

    private RepairLeaseHeartbeatService heartbeatService;

    private ReplicaRepairService repairService;


    // =========================================================
    // DATABASE CONFIGURATION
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
                "storeapp.replication-factor",
                () -> REPLICATION_FACTOR
        );

        registry.add(
                "storeapp.repair.lease-minutes",
                () -> 30
        );
    }


    // =========================================================
    // CLEANUP
    // =========================================================

    @AfterEach
    void shutDownHeartbeatService() {

        if (heartbeatService != null) {
            heartbeatService.shutdown();
        }
    }


    // =========================================================
    // MAIN TEST
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldCompleteRepairAfterCoordinatorCrashesBeforeFinalization()
            throws Exception {

        // -----------------------------------------------------
        // 1. CREATE THE DATABASE RECORDS
        // -----------------------------------------------------

        UUID objectId = createObjectAndChunk();

        UUID oldRepairToken = UUID.randomUUID();

        // Node 1 contains a verified, available source replica.
        insertReplica(
                objectId,
                NODE_1.id(),
                "AVAILABLE",
                null,
                null
        );

        /*
         * Node 2 received the physical chunk before the previous
         * coordinator crashed.
         *
         * PostgreSQL still considers its replica PENDING.
         */
        insertReplica(
                objectId,
                NODE_2.id(),
                "PENDING",
                Instant.now().minus(Duration.ofMinutes(10)),
                oldRepairToken
        );


        // -----------------------------------------------------
        // 2. SIMULATE THE PHYSICAL CHUNK ALREADY EXISTING
        // -----------------------------------------------------

        /*
         * This represents the destination storage node's existing
         * physical contents from the previous coordinator.
         *
         * The storage-node module independently verifies that an
         * identical upload retry succeeds without overwriting data.
         */
        AtomicReference<byte[]> existingDestinationContents =
                new AtomicReference<>(CHUNK_DATA.clone());

        AtomicInteger destinationUploadAttempts =
                new AtomicInteger();

        AtomicReference<UUID> newRepairToken =
                new AtomicReference<>();


        // -----------------------------------------------------
        // 3. CONFIGURE THE REAL REPAIR SERVICE
        // -----------------------------------------------------

        configureRepairService(objectId);


        // -----------------------------------------------------
        // 4. RECOVER THE PREVIOUS COORDINATOR'S ABANDONED CLAIM
        // -----------------------------------------------------

        int recovered =
                metadataService.recoverExpiredRepairClaims(50);

        assertEquals(
                1,
                recovered,
                "The previous coordinator's expired claim should be recovered."
        );

        ReplicaState recoveredState =
                findReplica(objectId, NODE_2.id());

        assertEquals("FAILED", recoveredState.status());

        assertNull(recoveredState.repairLeaseToken());

        assertNull(recoveredState.repairLeaseUntil());


        // -----------------------------------------------------
        // 5. CONFIGURE SOURCE DOWNLOAD
        // -----------------------------------------------------

        /*
         * The actual ReplicaRepairService calls copyChunkTo()
         * to download the original chunk from Node 1.
         *
         * Write the expected bytes into its supplied output stream.
         */
        doAnswer(invocation -> {

            OutputStream output = invocation.getArgument(3);

            output.write(CHUNK_DATA);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(NODE_1),
                eq(objectId),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );


        // -----------------------------------------------------
        // 6. CONFIGURE DESTINATION RETRY
        // -----------------------------------------------------

        /*
         * The destination already has the original bytes.
         *
         * Simulate its idempotent retry response:
         * identical content is accepted and its actual metadata
         * is returned without replacing the existing data.
         */
        when(storageNodeClient.storeChunk(
                eq(NODE_2),
                eq(objectId),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenAnswer(invocation -> {

            destinationUploadAttempts.incrementAndGet();

            Resource resource = invocation.getArgument(3);

            byte[] retryContents;

            try (InputStream input = resource.getInputStream()) {

                retryContents = input.readAllBytes();
            }

            // The source download must match the original chunk.
            assertArrayEquals(
                    CHUNK_DATA,
                    retryContents,
                    "The coordinator must upload the correct source contents."
            );

            // The destination's existing physical copy must be identical.
            assertArrayEquals(
                    existingDestinationContents.get(),
                    retryContents,
                    "The retry must match the already stored destination chunk."
            );

            /*
             * Read the actual database ownership token while the
             * repair operation is still running.
             *
             * This confirms Coordinator 2 acquired a new lease before
             * attempting the physical destination upload.
             */
            UUID activeToken = jdbcTemplate.queryForObject(
                    """
                    SELECT repair_lease_token
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = ?
                      AND node_id = ?
                    """,
                    UUID.class,
                    objectId,
                    CHUNK_NUMBER,
                    NODE_2.id()
            );

            assertNotNull(activeToken);

            assertNotEquals(
                    oldRepairToken,
                    activeToken,
                    "The new coordinator must receive a new repair token."
            );

            assertEquals(
                    "PENDING",
                    findReplica(objectId, NODE_2.id()).status(),
                    "The replica must remain PENDING until destination verification."
            );

            newRepairToken.set(activeToken);

            // Return the metadata of the already existing physical chunk.
            return new StoredChunkResponse(
                    CHUNK_DATA.length,
                    CHUNK_CHECKSUM
            );
        });


        // -----------------------------------------------------
        // 7. RETRY THE REPAIR THROUGH THE ACTUAL SERVICE
        // -----------------------------------------------------

        UnderReplicatedChunkProjection chunk =
                mock(UnderReplicatedChunkProjection.class);

        when(chunk.getObjectId()).thenReturn(objectId);

        when(chunk.getChunkNumber()).thenReturn(CHUNK_NUMBER);

        when(chunk.getSizeBytes()).thenReturn((long) CHUNK_DATA.length);

        when(chunk.getChecksumSha256()).thenReturn(CHUNK_CHECKSUM);


        boolean repaired = repairService.repairChunk(chunk);

        assertTrue(
                repaired,
                "The new coordinator should successfully repair the replica."
        );


        // -----------------------------------------------------
        // 8. VERIFY A NEW OWNERSHIP TOKEN WAS USED
        // -----------------------------------------------------

        assertNotNull(newRepairToken.get());

        assertNotEquals(
                oldRepairToken,
                newRepairToken.get()
        );


        // -----------------------------------------------------
        // 9. VERIFY THE EXISTING PHYSICAL DATA WAS REUSED
        // -----------------------------------------------------

        assertEquals(
                1,
                destinationUploadAttempts.get(),
                "Coordinator 2 should make one destination retry."
        );

        assertArrayEquals(
                CHUNK_DATA,
                existingDestinationContents.get(),
                "The existing physical chunk must remain unchanged."
        );


        // -----------------------------------------------------
        // 10. VERIFY POSTGRESQL FINALIZATION
        // -----------------------------------------------------

        ReplicaState completedState =
                findReplica(objectId, NODE_2.id());

        assertEquals(
                "AVAILABLE",
                completedState.status(),
                "The verified destination replica should become AVAILABLE."
        );

        assertNull(
                completedState.repairLeaseToken(),
                "The completed repair must release its token."
        );

        assertNull(
                completedState.repairLeaseUntil(),
                "The completed repair must release its expiration."
        );


        // -----------------------------------------------------
        // 11. VERIFY THE ORIGINAL SOURCE IS STILL AVAILABLE
        // -----------------------------------------------------

        ReplicaState sourceState =
                findReplica(objectId, NODE_1.id());

        assertEquals("AVAILABLE", sourceState.status());


        // -----------------------------------------------------
        // 12. VERIFY A STALE FAILURE CALLBACK CANNOT DOWNGRADE IT
        // -----------------------------------------------------

        /*
         * Simulate the previous coordinator waking up and attempting
         * to report a failure using its expired ownership token.
         *
         * It must not turn the new owner's AVAILABLE replica into FAILED.
         */
        metadataService.markRepairReplicaFailed(
                objectId,
                CHUNK_NUMBER,
                NODE_2.id(),
                oldRepairToken
        );

        assertEquals(
                "AVAILABLE",
                findReplica(objectId, NODE_2.id()).status(),
                "A stale coordinator must not downgrade the completed replica."
        );
    }


    // =========================================================
    // REPAIR SERVICE CONFIGURATION
    // =========================================================

    private void configureRepairService(UUID objectId) {

        // Build the same three-node configuration used by StoreApp.
        nodeProperties = new StorageNodeProperties(
                List.of(NODE_1, NODE_2, NODE_3),
                REPLICATION_FACTOR
        );

        storageNodeClient = mock(StorageNodeClient.class);

        healthMonitor = mock(StorageNodeHealthMonitor.class);

        placementService = mock(ChunkPlacementService.class);

        storeAppMetrics = mock(StoreAppMetrics.class);

        // All configured storage nodes are available for this test.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2, NODE_3));

        // The failed replica on Node 2 is selected for repair.
        when(placementService.selectRepairTarget(
                eq(objectId),
                eq(CHUNK_NUMBER),
                anySet()
        )).thenReturn(Optional.of(NODE_2));

        /*
         * Reuse the same heartbeat configuration as the existing
         * ReplicaRepairServiceTest.
         *
         * The renewal interval is longer than this test's execution.
         */
        heartbeatService = new RepairLeaseHeartbeatService(
                metadataService,
                30,
                29 * 60
        );

        // Construct the actual production repair service.
        repairService = new ReplicaRepairService(
                replicaRepository,
                storageNodeClient,
                healthMonitor,
                placementService,
                metadataService,
                nodeProperties,
                heartbeatService,
                storeAppMetrics
        );

        ReflectionTestUtils.setField(
                repairService,
                "repairLeaseMinutes",
                30L
        );
    }


    // =========================================================
    // DATABASE FIXTURE: OBJECT AND CHUNK
    // =========================================================

    private UUID createObjectAndChunk() {

        UUID objectId = UUID.randomUUID();

        // Create an ACTIVE distributed object.
        jdbcTemplate.update(
                """
                INSERT INTO objects (
                    id,
                    original_filename,
                    size_bytes,
                    status,
                    created_at,
                    updated_at,
                    storage_mode
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?
                )
                """,
                objectId,
                "repair-crash-recovery-test.bin",
                CHUNK_DATA.length,
                "ACTIVE",
                "DISTRIBUTED"
        );

        // Create the actual logical chunk metadata.
        jdbcTemplate.update(
                """
                INSERT INTO object_chunks (
                    object_id,
                    chunk_number,
                    size_bytes,
                    checksum_sha256,
                    created_at
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                CHUNK_NUMBER,
                CHUNK_DATA.length,
                CHUNK_CHECKSUM
        );

        return objectId;
    }


    // =========================================================
    // DATABASE FIXTURE: REPLICAS
    // =========================================================

    private void insertReplica(
            UUID objectId,
            String nodeId,
            String status,
            Instant leaseUntil,
            UUID leaseToken
    ) {

        Timestamp leaseTimestamp = leaseUntil == null
                ? null
                : Timestamp.from(leaseUntil);

        jdbcTemplate.update(
                """
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at,
                    repair_lease_until,
                    repair_lease_token
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?, ?
                )
                """,
                objectId,
                CHUNK_NUMBER,
                nodeId,
                status,
                leaseTimestamp,
                leaseToken
        );
    }


    // =========================================================
    // DATABASE VERIFICATION
    // =========================================================

    private ReplicaState findReplica(
            UUID objectId,
            String nodeId
    ) {

        return jdbcTemplate.queryForObject(
                """
                SELECT
                    status,
                    repair_lease_token,
                    repair_lease_until
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                (resultSet, rowNumber) -> new ReplicaState(
                        resultSet.getString("status"),
                        resultSet.getObject(
                                "repair_lease_token",
                                UUID.class
                        ),
                        resultSet.getTimestamp("repair_lease_until")
                ),
                objectId,
                CHUNK_NUMBER,
                nodeId
        );
    }


    private record ReplicaState(
            String status,
            UUID repairLeaseToken,
            Timestamp repairLeaseUntil
    ) {
    }


    // =========================================================
    // CHECKSUM HELPER
    // =========================================================

    private static String calculateChecksum(byte[] contents) {

        try {

            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(contents)
            );

        } catch (Exception exception) {

            throw new IllegalStateException(
                    "Unable to calculate test chunk checksum.",
                    exception
            );
        }
    }
}