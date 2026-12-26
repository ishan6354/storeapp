package com.stranger.application.repository;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
// Spring Boot 4 Data JPA test annotations.
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PostgreSQL integration tests for replica repair scheduling.
 *
 * These tests verify that previously examined chunks move
 * behind chunks that have not yet been examined.
 */
@Testcontainers
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
class ObjectChunkRepositoryRepairSchedulingTest {

    private static final int REPLICATION_FACTOR = 2;

    private static final int BATCH_SIZE = 50;

    private static final int TOTAL_CHUNKS = 60;

    private static final List<String> HEALTHY_NODE_IDS = List.of(
            "storage-node-1",
            "storage-node-2",
            "storage-node-3"
    );

    private static final String CHECKSUM = "0".repeat(64);

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("storeapp_test")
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
                "spring.liquibase.enabled",
                () -> true
        );
    }

    @Autowired
    private ObjectChunkRepository chunkRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void shouldPrioritizeNeverCheckedChunksOverRecentlyCheckedChunks() {

        // Arrange: create 60 under-replicated logical chunks.
        UUID objectId = UUID.randomUUID();

        insertDistributedObject(objectId);

        insertUnderReplicatedChunks(objectId);

        // Act 1: retrieve the first batch.
        List<UnderReplicatedChunkProjection> firstBatch =
                chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                        REPLICATION_FACTOR,
                        BATCH_SIZE,
                        HEALTHY_NODE_IDS
                );

        // Assert: the first batch contains the oldest 50 chunks.
        assertEquals(BATCH_SIZE, firstBatch.size());

        assertEquals(
                IntStream.rangeClosed(1, BATCH_SIZE)
                        .boxed()
                        .toList(),
                firstBatch.stream()
                        .map(UnderReplicatedChunkProjection::getChunkNumber)
                        .toList()
        );

        // Mark every chunk in the first batch as examined.
        for (UnderReplicatedChunkProjection chunk : firstBatch) {

            int updatedRows = chunkRepository.markRepairChecked(
                    chunk.getObjectId(),
                    chunk.getChunkNumber()
            );

            assertEquals(
                    1,
                    updatedRows,
                    "The repair-check timestamp should update one logical chunk."
            );
        }

        // Act 2: retrieve another batch.
        List<UnderReplicatedChunkProjection> secondBatch =
                chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                        REPLICATION_FACTOR,
                        BATCH_SIZE,
                        HEALTHY_NODE_IDS
                );

        // Assert: the remaining 10 unchecked chunks appear first.
        assertEquals(BATCH_SIZE, secondBatch.size());

        List<Integer> expectedUncheckedChunks =
                IntStream.rangeClosed(51, TOTAL_CHUNKS)
                        .boxed()
                        .toList();

        List<Integer> actualFirstTen =
                secondBatch.subList(0, 10)
                        .stream()
                        .map(UnderReplicatedChunkProjection::getChunkNumber)
                        .toList();

        assertEquals(
                expectedUncheckedChunks,
                actualFirstTen,
                "Never-checked chunks must receive priority over recently checked chunks."
        );

        assertTrue(
                secondBatch.stream()
                        .anyMatch(chunk -> chunk.getChunkNumber() == 60),
                "The newest unchecked chunk must eventually appear in the repair batch."
        );
    }

    /**
     * Creates an ACTIVE distributed object.
     */
    private void insertDistributedObject(UUID objectId) {

        Timestamp now = Timestamp.from(Instant.now());

        jdbcTemplate.update("""
                INSERT INTO objects (
                    id,
                    original_filename,
                    size_bytes,
                    status,
                    created_at,
                    updated_at,
                    storage_mode
                )
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, 'DISTRIBUTED')
                """,
                objectId,
                "repair-scheduling-test.bin",
                TOTAL_CHUNKS * 1024L,
                now,
                now
        );
    }

    /**
     * Creates 60 logical chunks.
     *
     * Each chunk has one AVAILABLE replica.
     * Since the required replication factor is two,
     * every chunk is under-replicated.
     *
     * Creation timestamps are deliberately staggered so
     * the original creation-time ordering is deterministic.
     */
    private void insertUnderReplicatedChunks(UUID objectId) {

        Instant baseTime = Instant.now().minus(1, ChronoUnit.DAYS);

        for (int chunkNumber = 1;
             chunkNumber <= TOTAL_CHUNKS;
             chunkNumber++) {

            Timestamp createdAt = Timestamp.from(
                    baseTime.plus(chunkNumber, ChronoUnit.SECONDS)
            );

            jdbcTemplate.update("""
                    INSERT INTO object_chunks (
                        object_id,
                        chunk_number,
                        size_bytes,
                        checksum_sha256,
                        created_at,
                        last_repair_checked_at
                    )
                    VALUES (?, ?, ?, ?, ?, NULL)
                    """,
                    objectId,
                    chunkNumber,
                    1024L,
                    CHECKSUM,
                    createdAt
            );

            // One available replica is insufficient for RF = 2.
            jdbcTemplate.update("""
                    INSERT INTO object_chunk_replicas (
                        object_id,
                        chunk_number,
                        node_id,
                        status,
                        created_at,
                        updated_at
                    )
                    VALUES (?, ?, ?, 'AVAILABLE', ?, ?)
                    """,
                    objectId,
                    chunkNumber,
                    HEALTHY_NODE_IDS.get(0),
                    createdAt,
                    createdAt
            );
        }
    }
}