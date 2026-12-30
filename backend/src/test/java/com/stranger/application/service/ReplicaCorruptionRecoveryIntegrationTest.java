package com.stranger.application.service;

import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.charset.StandardCharsets;

import java.security.MessageDigest;

import java.time.Instant;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Load the real metadata service and repository implementations.
@Import(DistributedChunkMetadataService.class)

// Every metadata-service operation should execute in its own transaction.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ReplicaCorruptionRecoveryIntegrationTest {

    // Start an isolated PostgreSQL database for this integration test.
    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String NODE_1 = "storage-node-1";
    private static final String NODE_2 = "storage-node-2";
    private static final String NODE_3 = "storage-node-3";

    private static final int CHUNK_NUMBER = 1;

    private static final int REPLICATION_FACTOR = 2;

    // Original content that every healthy replica should contain.
    private static final byte[] ORIGINAL_DATA =
            "StoreApp complete corruption recovery integration test"
                    .getBytes(StandardCharsets.UTF_8);

    // This corrupted content deliberately has the same size
    // as the original, so checksum verification must detect it.
    private static final byte[] CORRUPTED_DATA = createCorruptedData();

    private static final String ORIGINAL_CHECKSUM =
            calculateChecksum(ORIGINAL_DATA);

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private StorageNodeProperties nodeProperties;

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private ObjectChunkReplicaRepository replicaRepository;

    @Autowired
    private ObjectChunkRepository chunkRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // These dependencies simulate the external storage-node HTTP calls.
    private StorageNodeClient storageNodeClient;

    private StorageNodeHealthMonitor healthMonitor;

    private VerificationLeaseHeartbeatService verificationHeartbeat;

    private RepairLeaseHeartbeatService repairHeartbeat;

    // Stop heartbeat schedulers after the test.
    @AfterEach
    void shutdownHeartbeatServices() {

        if (verificationHeartbeat != null) {
            verificationHeartbeat.shutdown();
        }

        if (repairHeartbeat != null) {
            repairHeartbeat.shutdown();
        }
    }

    // Configure the isolated PostgreSQL container.
    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        // Run the application's actual Liquibase migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    // =========================================================
    // MAIN INTEGRATION TEST
    // =========================================================

    @Test
    void shouldDetectCorruptionCleanPhysicalReplicaAndRestoreReplicationFactor()
            throws Exception {

        // -----------------------------------------------------
        // 1. Arrange the initial database state.
        // -----------------------------------------------------

        UUID objectId = UUID.randomUUID();

        // Retrieve the actual configured storage nodes.
        StorageNodeProperties.Node node1 = findNode(NODE_1);
        StorageNodeProperties.Node node2 = findNode(NODE_2);

        // Insert one ACTIVE distributed object.
        insertObject(objectId);

        // Insert its logical chunk.
        insertChunk(objectId);

        // Node 1 and Node 2 initially have AVAILABLE replicas.
        insertReplica(objectId, NODE_1);
        insertReplica(objectId, NODE_2);

        // Make all three configured nodes healthy.
        healthMonitor = mock(StorageNodeHealthMonitor.class);

        when(healthMonitor.getAvailableNodes())
                .thenReturn(nodeProperties.nodes());

        // Mock only the network client.
        storageNodeClient = mock(StorageNodeClient.class);

        // Both source nodes are configured to return different data.
        configureStorageNodeReads(objectId);

        // -----------------------------------------------------
        // 2. Construct the actual verification service.
        // -----------------------------------------------------

        verificationHeartbeat =
                new VerificationLeaseHeartbeatService(metadataService);

        // Set the heartbeat interval normally injected by Spring.
        // The integration test completes well before this interval.
        ReflectionTestUtils.setField(
                verificationHeartbeat,
                "renewalIntervalSeconds",
                60L
        );

        ReplicaVerificationService verificationService =
                new ReplicaVerificationService(
                        nodeProperties,
                        healthMonitor,
                        storageNodeClient,
                        metadataService,
                        verificationHeartbeat
                );

        // -----------------------------------------------------
        // 3. Verify Node 1's physical replica.
        // -----------------------------------------------------

        ReplicaVerificationResult verificationResult =
                verificationService.verifyReplica(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_1,
                        ORIGINAL_DATA.length,
                        ORIGINAL_CHECKSUM
                );

        // The incorrect SHA-256 must be detected.
        assertEquals(
                ReplicaVerificationResult.CORRUPT,
                verificationResult
        );

        // Verify the actual PostgreSQL status.
        assertEquals(
                ChunkReplicaStatus.CORRUPT,
                findReplicaStatus(objectId, NODE_1)
        );

        // Node 2 must remain AVAILABLE.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                findReplicaStatus(objectId, NODE_2)
        );

        // -----------------------------------------------------
        // 4. Discover the corrupted replica using the real query.
        // -----------------------------------------------------

        List<String> healthyNodeIds = nodeProperties.nodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .toList();

        List<CorruptReplicaProjection> corruptReplicas =
                replicaRepository.findCorruptReplicasForCleanup(
                        healthyNodeIds,
                        50
                );

        // Only the corrupted Node 1 replica should be selected.
        assertEquals(1, corruptReplicas.size());

        CorruptReplicaProjection corruptReplica =
                corruptReplicas.get(0);

        assertEquals(objectId, corruptReplica.getObjectId());

        assertEquals(NODE_1, corruptReplica.getNodeId());

        // -----------------------------------------------------
        // 5. Construct the actual corruption cleanup service.
        // -----------------------------------------------------

        CorruptReplicaCleanupService cleanupService =
                new CorruptReplicaCleanupService(
                        nodeProperties,
                        healthMonitor,
                        storageNodeClient,
                        metadataService,
                        verificationService
                );

        // Configure the cleanup lease normally injected by Spring.
        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                10L
        );

        // -----------------------------------------------------
        // 6. Delete the corrupted physical copy.
        // -----------------------------------------------------

        boolean cleaned = cleanupService.cleanupCorruptReplica(
                corruptReplica
        );

        assertTrue(
                cleaned,
                "Corrupted physical replica should be cleaned successfully."
        );

        // Verify that the physical deletion was requested on Node 1.
        verify(storageNodeClient).deleteChunk(
                node1,
                objectId,
                CHUNK_NUMBER
        );

        // The database must now mark Node 1 as MISSING.
        assertEquals(
                ChunkReplicaStatus.MISSING,
                findReplicaStatus(objectId, NODE_1)
        );

        // The healthy Node 2 replica must remain untouched.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                findReplicaStatus(objectId, NODE_2)
        );

        // -----------------------------------------------------
        // 7. Discover the under-replicated chunk using PostgreSQL.
        // -----------------------------------------------------

        List<UnderReplicatedChunkProjection> underReplicatedChunks =
                chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                        REPLICATION_FACTOR,
                        50,
                        healthyNodeIds
                );

        // One AVAILABLE replica remains, but two are required.
        assertEquals(1, underReplicatedChunks.size());

        UnderReplicatedChunkProjection underReplicatedChunk =
                underReplicatedChunks.get(0);

        assertEquals(
                objectId,
                underReplicatedChunk.getObjectId()
        );

        assertEquals(
                CHUNK_NUMBER,
                underReplicatedChunk.getChunkNumber()
        );

        // -----------------------------------------------------
        // 8. Construct the actual repair service.
        // -----------------------------------------------------

        ChunkPlacementService placementService =
                new ChunkPlacementService(
                        nodeProperties,
                        healthMonitor
                );

        repairHeartbeat = new RepairLeaseHeartbeatService(
                metadataService,
                30,
                60
        );

        StoreAppMetrics metrics = mock(StoreAppMetrics.class);

        ReplicaRepairService repairService =
                new ReplicaRepairService(
                        replicaRepository,
                        storageNodeClient,
                        healthMonitor,
                        placementService,
                        metadataService,
                        nodeProperties,
                        repairHeartbeat,
                        metrics
                );

        // Set the repair lease duration normally injected by Spring.
        ReflectionTestUtils.setField(
                repairService,
                "repairLeaseMinutes",
                30L
        );

        // -----------------------------------------------------
        // 9. Configure the destination storage operation.
        // -----------------------------------------------------

        when(storageNodeClient.storeChunk(
                any(StorageNodeProperties.Node.class),
                eq(objectId),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        )).thenAnswer(invocation -> {

            // Retrieve the actual temporary resource produced by repair.
            Resource resource = invocation.getArgument(3);

            // Read the data that would be uploaded to the target node.
            try (InputStream input = resource.getInputStream()) {

                byte[] repairedData = input.readAllBytes();

                // The repair must use the original verified content,
                // not the previously corrupted bytes.
                assertArrayEquals(
                        ORIGINAL_DATA,
                        repairedData
                );
            }

            // Simulate a successful storage-node response.
            return new StoredChunkResponse(
                    ORIGINAL_DATA.length,
                    ORIGINAL_CHECKSUM
            );
        });

        // -----------------------------------------------------
        // 10. Execute the actual repair service.
        // -----------------------------------------------------

        boolean repaired = repairService.repairChunk(
                underReplicatedChunk
        );

        assertTrue(
                repaired,
                "Replica repair should restore the required replication factor."
        );

        // -----------------------------------------------------
        // 11. Verify final PostgreSQL state.
        // -----------------------------------------------------

        Integer availableReplicaCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND status = 'AVAILABLE'
                """,
                Integer.class,
                objectId,
                CHUNK_NUMBER
        );

        assertNotNull(availableReplicaCount);

        // The configured replication factor must be restored.
        assertEquals(
                REPLICATION_FACTOR,
                availableReplicaCount
        );

        // The original healthy source must still be available.
        assertEquals(
                ChunkReplicaStatus.AVAILABLE,
                findReplicaStatus(objectId, NODE_2)
        );

        // No replica should remain CORRUPT.
        Integer corruptReplicaCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND status = 'CORRUPT'
                """,
                Integer.class,
                objectId,
                CHUNK_NUMBER
        );

        assertEquals(0, corruptReplicaCount);

        // No cleanup leases should remain active after completion.
        Integer activeCleanupLeases = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND cleanup_lease_token IS NOT NULL
                """,
                Integer.class,
                objectId
        );

        assertEquals(0, activeCleanupLeases);

        // No repair leases should remain active after completion.
        Integer activeRepairLeases = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND repair_lease_token IS NOT NULL
                """,
                Integer.class,
                objectId
        );

        assertEquals(0, activeRepairLeases);

        // Confirm the repaired data was uploaded to a storage node.
        verify(storageNodeClient).storeChunk(
                any(StorageNodeProperties.Node.class),
                eq(objectId),
                eq(CHUNK_NUMBER),
                any(Resource.class)
        );

        System.out.println(
                "Corruption recovery integration test passed."
        );

        System.out.println(
                "Object: " + objectId
        );

        System.out.println(
                "Original corrupted replica: " + NODE_1
        );

        System.out.println(
                "Healthy source replica: " + NODE_2
        );

        System.out.println(
                "Final AVAILABLE replicas: " + availableReplicaCount
        );
    }

    // =========================================================
    // STORAGE NODE CONFIGURATION
    // =========================================================

    private StorageNodeProperties.Node findNode(String nodeId) {

        // Resolve a configured node using its actual application settings.
        return nodeProperties.nodes()
                .stream()
                .filter(node -> node.id().equals(nodeId))
                .findFirst()
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Storage node is not configured: " + nodeId
                        )
                );
    }

    // =========================================================
    // MOCKED STORAGE-NODE READ OPERATIONS
    // =========================================================

    private void configureStorageNodeReads(UUID objectId)
            throws IOException {

        // Simulate physical reads from storage nodes.
        doAnswer(invocation -> {

            StorageNodeProperties.Node sourceNode =
                    invocation.getArgument(0);

            UUID requestedObjectId = invocation.getArgument(1);

            int requestedChunkNumber = invocation.getArgument(2);

            OutputStream output = invocation.getArgument(3);

            // Validate the requested object and chunk.
            assertEquals(objectId, requestedObjectId);

            assertEquals(CHUNK_NUMBER, requestedChunkNumber);

            // Node 1 returns incorrect content.
            if (sourceNode.id().equals(NODE_1)) {

                output.write(CORRUPTED_DATA);

                return null;
            }

            // Node 2 returns the original valid content.
            if (sourceNode.id().equals(NODE_2)) {

                output.write(ORIGINAL_DATA);

                return null;
            }

            throw new IOException(
                    "Unexpected storage-node source: " + sourceNode.id()
            );

        }).when(storageNodeClient).copyChunkTo(
                any(StorageNodeProperties.Node.class),
                eq(objectId),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    // =========================================================
    // DATABASE FIXTURE METHODS
    // =========================================================

    private void insertObject(UUID objectId) {

        // Create the parent object in ACTIVE DISTRIBUTED mode.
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
                "corruption-recovery-test.txt",
                ORIGINAL_DATA.length,
                "ACTIVE",
                "DISTRIBUTED"
        );
    }

    private void insertChunk(UUID objectId) {

        // Insert the logical chunk and its original checksum.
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
                ORIGINAL_DATA.length,
                ORIGINAL_CHECKSUM
        );
    }

    private void insertReplica(UUID objectId, String nodeId) {

        // Insert an AVAILABLE physical replica.
        jdbcTemplate.update(
                """
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                CHUNK_NUMBER,
                nodeId,
                "AVAILABLE"
        );
    }

    private ChunkReplicaStatus findReplicaStatus(
            UUID objectId,
            String nodeId
    ) {

        // Read the actual replica state from PostgreSQL.
        String status = jdbcTemplate.queryForObject(
                """
                SELECT status
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                String.class,
                objectId,
                CHUNK_NUMBER,
                nodeId
        );

        return ChunkReplicaStatus.valueOf(status);
    }

    // =========================================================
    // CHECKSUM HELPERS
    // =========================================================

    private static byte[] createCorruptedData() {

        // Start with the original contents.
        byte[] corrupted = ORIGINAL_DATA.clone();

        // Change one byte without changing the total size.
        corrupted[0] = (byte) (corrupted[0] ^ 1);

        return corrupted;
    }

    private static String calculateChecksum(byte[] data) {

        // Calculate the SHA-256 checksum used by StoreApp.
        try {

            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(data)
            );

        } catch (Exception exception) {

            throw new IllegalStateException(
                    "Unable to calculate the SHA-256 checksum.",
                    exception
            );
        }
    }
}