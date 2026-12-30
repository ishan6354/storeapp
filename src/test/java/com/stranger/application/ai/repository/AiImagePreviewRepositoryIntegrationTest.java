package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiImagePreview;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;


/**
 * PostgreSQL integration tests for generated image preview cleanup.
 *
 * These tests use the actual Liquibase schema and PostgreSQL row locking.
 */
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class AiImagePreviewRepositoryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");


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
    }


    @Autowired
    private AiImagePreviewRepository previewRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;


    // =========================================================
    // TEST HELPERS
    // =========================================================

    /**
     * Inserts a valid user, IMAGE_GENERATION job and preview.
     *
     * Each preview receives its own owner and AI job so the real
     * database foreign-key and uniqueness constraints are exercised.
     */
    private UUID insertPreview(
            String status,
            Instant createdAt,
            Instant expiresAt,
            Instant fileDeletedAt
    ) {

        UUID previewId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users(id, email, password_hash)
                VALUES (?, ?, ?)
                """,
                ownerId,
                UUID.randomUUID() + "@preview-test.local",
                "test-password-hash"
        );

        jdbcTemplate.update(
                """
                INSERT INTO ai_jobs(
                    id,
                    owner_id,
                    job_type,
                    request_payload,
                    max_attempts
                )
                VALUES (?, ?, 'IMAGE_GENERATION', '{}', 3)
                """,
                jobId,
                ownerId
        );

        Instant savedAt =
                "SAVED".equals(status)
                        ? createdAt.plusSeconds(1)
                        : null;

        Instant discardedAt =
                "DISCARDED".equals(status)
                        ? createdAt.plusSeconds(1)
                        : null;

        Instant expiredAt =
                "EXPIRED".equals(status)
                        ? createdAt.plusSeconds(1)
                        : null;

        jdbcTemplate.update(
                """
                INSERT INTO ai_image_previews(
                    id,
                    owner_id,
                    ai_job_id,
                    target_object_id,
                    content_type,
                    size_bytes,
                    checksum_sha256,
                    width,
                    height,
                    generation_seed,
                    generation_duration_ms,
                    status,
                    created_at,
                    expires_at,
                    saved_at,
                    discarded_at,
                    expired_at,
                    file_deleted_at
                )
                VALUES (
                    ?, ?, ?, ?, 'image/png', 1024,
                    ?, 512, 512, 12345, 1500,
                    ?, ?, ?, ?, ?, ?, ?
                )
                """,
                previewId,
                ownerId,
                jobId,
                UUID.randomUUID(),
                "a".repeat(64),
                status,
                Timestamp.from(createdAt),
                Timestamp.from(expiresAt),
                toTimestamp(savedAt),
                toTimestamp(discardedAt),
                toTimestamp(expiredAt),
                toTimestamp(fileDeletedAt)
        );

        return previewId;
    }


    private Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
    /**
     * Removes all database records created for one test preview.
     *
     * The preview references its AI job, and the job references its owner.
     * Delete them in foreign-key-safe order.
     */
    private void deletePreviewTestData(UUID previewId) {

        List<UUID[]> references = jdbcTemplate.query(
                """
                SELECT owner_id, ai_job_id
                FROM ai_image_previews
                WHERE id = ?
                """,
                (resultSet, rowNumber) -> new UUID[]{
                        resultSet.getObject("owner_id", UUID.class),
                        resultSet.getObject("ai_job_id", UUID.class)
                },
                previewId
        );

        if (references.isEmpty()) {
            return;
        }

        UUID ownerId = references.get(0)[0];
        UUID jobId = references.get(0)[1];

        jdbcTemplate.update(
                "DELETE FROM ai_image_previews WHERE id = ?",
                previewId
        );

        jdbcTemplate.update(
                "DELETE FROM ai_jobs WHERE id = ?",
                jobId
        );

        jdbcTemplate.update(
                "DELETE FROM users WHERE id = ?",
                ownerId
        );
    }


    // =========================================================
    // TEST 1: Expired READY previews.
    // =========================================================

    @Test
    void shouldSelectOnlyExpiredReadyPreviews() {

        Instant now = Instant.now();

        UUID expiredPreview = insertPreview(
                "READY",
                now.minusSeconds(7200),
                now.minusSeconds(3600),
                null
        );

        insertPreview(
                "READY",
                now,
                now.plusSeconds(3600),
                null
        );

        insertPreview(
                "DISCARDED",
                now.minusSeconds(7200),
                now.plusSeconds(3600),
                null
        );

        List<AiImagePreview> results =
                previewRepository.findExpiredReadyPreviewsForUpdate(
                        now,
                        50
                );

        assertEquals(1, results.size());
        assertEquals(expiredPreview, results.get(0).getId());
    }


    // =========================================================
    // TEST 2: Terminal previews awaiting physical deletion.
    // =========================================================

    @Test
    void shouldSelectOnlyTerminalPreviewsAwaitingFileCleanup() {

        Instant now = Instant.now();

        UUID discardedPreview = insertPreview(
                "DISCARDED",
                now.minusSeconds(600),
                now.plusSeconds(3600),
                null
        );

        UUID savedPreview = insertPreview(
                "SAVED",
                now.minusSeconds(500),
                now.plusSeconds(3600),
                null
        );

        UUID expiredPreview = insertPreview(
                "EXPIRED",
                now.minusSeconds(1800),
                now.minusSeconds(1200),
                null
        );

        // Already-cleaned preview must not be selected again.
        insertPreview(
                "DISCARDED",
                now.minusSeconds(400),
                now.plusSeconds(3600),
                now.minusSeconds(10)
        );

        List<AiImagePreview> results =
                previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                        50
                );

        assertEquals(3, results.size());

        assertTrue(results.stream().anyMatch(
                preview -> preview.getId().equals(discardedPreview)
        ));

        assertTrue(results.stream().anyMatch(
                preview -> preview.getId().equals(savedPreview)
        ));

        assertTrue(results.stream().anyMatch(
                preview -> preview.getId().equals(expiredPreview)
        ));
    }


    // =========================================================
    // TEST 3: Concurrent coordinators use SKIP LOCKED.
    // =========================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shouldSkipRowsAlreadyLockedByAnotherCoordinator()
            throws Exception {

        Instant now = Instant.now();

        // The first preview must sort before the second one.
        UUID firstPreview = insertPreview(
                "DISCARDED",
                now.minusSeconds(120),
                now.plusSeconds(3600),
                null
        );

        UUID secondPreview = insertPreview(
                "DISCARDED",
                now.minusSeconds(60),
                now.plusSeconds(3600),
                null
        );

        CountDownLatch firstTransactionLockedRow =
                new CountDownLatch(1);

        CountDownLatch releaseFirstTransaction =
                new CountDownLatch(1);

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            Future<UUID> firstCoordinator = executor.submit(() -> {

                TransactionTemplate transaction =
                        new TransactionTemplate(transactionManager);

                return transaction.execute(status -> {

                    List<AiImagePreview> claimed =
                            previewRepository
                                    .findTerminalPreviewsPendingFileCleanupForUpdate(
                                            1
                                    );

                    assertEquals(1, claimed.size());

                    firstTransactionLockedRow.countDown();

                    try {

                        if (!releaseFirstTransaction.await(
                                10,
                                TimeUnit.SECONDS
                        )) {

                            throw new IllegalStateException(
                                    "Timed out waiting to release the first transaction."
                            );
                        }

                    } catch (InterruptedException exception) {

                        Thread.currentThread().interrupt();

                        throw new IllegalStateException(
                                "First coordinator was interrupted.",
                                exception
                        );
                    }

                    return claimed.get(0).getId();
                });
            });


            // Wait until coordinator 1 holds the earliest preview row.
            assertTrue(
                    firstTransactionLockedRow.await(
                            10,
                            TimeUnit.SECONDS
                    ),
                    "First coordinator did not acquire its row lock."
            );


            // Coordinator 2 must skip the locked row and claim the next one.
            TransactionTemplate secondTransaction =
                    new TransactionTemplate(transactionManager);

            UUID secondCoordinator = secondTransaction.execute(status -> {

                List<AiImagePreview> claimed =
                        previewRepository
                                .findTerminalPreviewsPendingFileCleanupForUpdate(
                                        1
                                );

                assertEquals(1, claimed.size());

                return claimed.get(0).getId();
            });


            assertEquals(secondPreview, secondCoordinator);

            // Release coordinator 1 and verify its original claim.
            releaseFirstTransaction.countDown();

            assertEquals(
                    firstPreview,
                    firstCoordinator.get(10, TimeUnit.SECONDS)
            );

        } finally {

            // Release coordinator 1 before cleaning up its records.
            releaseFirstTransaction.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(10, TimeUnit.SECONDS),
                    "Test executor did not terminate."
            );

            // The concurrency test runs outside the default test transaction.
            // Explicitly remove its committed test records.
            deletePreviewTestData(firstPreview);
            deletePreviewTestData(secondPreview);
        }
    }
}