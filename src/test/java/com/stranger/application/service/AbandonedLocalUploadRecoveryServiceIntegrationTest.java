package com.stranger.application.service;

import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(AbandonedLocalUploadRecoveryService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AbandonedLocalUploadRecoveryServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired
    private AbandonedLocalUploadRecoveryService recoveryService;

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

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

    /*
     * Each test uses the same PostgreSQL container.
     * Remove fixtures left by previous tests or test runs.
     */
    @BeforeEach
    void cleanPreviousFixtures() {
        jdbcTemplate.update(
                "DELETE FROM objects WHERE original_filename = ?",
                "upload-recovery-test.bin"
        );
    }
    private static final Duration UPLOAD_TIMEOUT =
            Duration.ofMinutes(30);

    private Instant cutoff() {
        return Instant.now().minus(UPLOAD_TIMEOUT);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldClaimOnlyStaleLocalUploadingObjects() {

        UUID staleLocal = UUID.randomUUID();
        UUID staleDistributed = UUID.randomUUID();
        UUID activeLocal = UUID.randomUUID();
        UUID freshLocal = UUID.randomUUID();
        UUID failedLocal = UUID.randomUUID();

        insertObject(staleLocal, "UPLOADING", "LOCAL", true);
        insertObject(staleDistributed, "UPLOADING", "DISTRIBUTED", true);
        insertObject(activeLocal, "ACTIVE", "LOCAL", true);
        insertObject(freshLocal, "UPLOADING", "LOCAL", false);
        insertObject(failedLocal, "FAILED", "LOCAL", true);

        List<UUID> claimed = recoveryService.claimStaleLocalUploads(
                cutoff(),
                50
        );

        assertEquals(List.of(staleLocal), claimed);

        assertEquals("DELETING", getStatus(staleLocal));
        assertEquals("UPLOADING", getStatus(staleDistributed));
        assertEquals("ACTIVE", getStatus(activeLocal));
        assertEquals("UPLOADING", getStatus(freshLocal));
        assertEquals("FAILED", getStatus(failedLocal));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldRespectRecoveryBatchSize() {

        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();

        insertObject(first, "UPLOADING", "LOCAL", true);
        insertObject(second, "UPLOADING", "LOCAL", true);
        insertObject(third, "UPLOADING", "LOCAL", true);

        List<UUID> claimed = recoveryService.claimStaleLocalUploads(
                cutoff(),
                2
        );

        assertEquals(2, claimed.size());

        long deletingCount = List.of(first, second, third)
                .stream()
                .filter(id -> "DELETING".equals(getStatus(id)))
                .count();

        assertEquals(2, deletingCount);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldSkipUploadLockedByAnotherTransaction() {

        UUID objectId = UUID.randomUUID();

        insertObject(objectId, "UPLOADING", "LOCAL", true);

        Instant recoveryCutoff = cutoff();

        TransactionTemplate firstTransaction =
                new TransactionTemplate(transactionManager);

        TransactionTemplate competingTransaction =
                new TransactionTemplate(transactionManager);

        competingTransaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );

        firstTransaction.execute(status -> {

            /*
             * Simulate an active uploader holding the object row lock.
             */
            List<UUID> locked = objectRepository
                    .findStaleLocalUploadingObjectsForUpdate(
                            recoveryCutoff,
                            50
                    );

            assertEquals(List.of(objectId), locked);

            /*
             * A separate transaction attempts recovery.
             *
             * SKIP LOCKED must prevent it from claiming this object.
             */
            List<UUID> competingClaims = competingTransaction.execute(
                    innerStatus ->
                            recoveryService.claimStaleLocalUploads(
                                    recoveryCutoff,
                                    50
                            )
            );

            assertNotNull(competingClaims);
            assertTrue(competingClaims.isEmpty());

            return null;
        });

        /*
         * After the uploader transaction releases its lock,
         * recovery should be able to claim the stale object.
         */
        List<UUID> claimedAfterRelease =
                recoveryService.claimStaleLocalUploads(
                        recoveryCutoff,
                        50
                );

        assertEquals(List.of(objectId), claimedAfterRelease);
        assertEquals("DELETING", getStatus(objectId));
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldNotMarkActiveOrDeletingObjectsAsFailed() {

        UUID uploading = UUID.randomUUID();
        UUID active = UUID.randomUUID();
        UUID deleting = UUID.randomUUID();

        insertObject(uploading, "UPLOADING", "LOCAL", false);
        insertObject(active, "ACTIVE", "LOCAL", false);
        insertObject(deleting, "DELETING", "LOCAL", false);

        assertEquals(
                1,
                objectRepository.markFailedIfStillUploading(uploading)
        );

        assertEquals(
                0,
                objectRepository.markFailedIfStillUploading(active)
        );

        assertEquals(
                0,
                objectRepository.markFailedIfStillUploading(deleting)
        );

        assertEquals("FAILED", getStatus(uploading));
        assertEquals("ACTIVE", getStatus(active));
        assertEquals("DELETING", getStatus(deleting));
    }

    private void insertObject(
            UUID objectId,
            String status,
            String storageMode,
            boolean stale
    ) {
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
                VALUES (
                    ?, ?, ?, ?,
                    CASE
                        WHEN ? THEN CURRENT_TIMESTAMP - INTERVAL '2 hours'
                        ELSE CURRENT_TIMESTAMP
                    END,
                    CURRENT_TIMESTAMP,
                    ?
                )
                """,
                objectId,
                "upload-recovery-test.bin",
                100L,
                status,
                stale,
                storageMode
        );
    }

    private String getStatus(UUID objectId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM objects WHERE id = ?",
                String.class,
                objectId
        );
    }
}