package com.stranger.application.repository;

import org.junit.jupiter.api.Test;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that PostgreSQL advisory locks coordinate
 * independent coordinator instances.
 *
 * Each coordinator has its own repository and JDBC template.
 * Both connect to the same PostgreSQL database.
 */
@Testcontainers
class UploadPartLockRepositoryConcurrencyTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    @Test
    void shouldSerializeConcurrentAccessToSameUploadPart()
            throws Exception {

        UUID uploadId = UUID.randomUUID();
        int partNumber = 1;

        // Both coordinators connect to the same PostgreSQL database.
        DataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()
        );

        // Simulate two independent coordinator instances.
        UploadPartLockRepository coordinatorOne =
                new UploadPartLockRepository(
                        new JdbcTemplate(dataSource)
                );

        UploadPartLockRepository coordinatorTwo =
                new UploadPartLockRepository(
                        new JdbcTemplate(dataSource)
                );

        // Each coordinator manages its own transaction.
        TransactionTemplate coordinatorOneTransaction =
                new TransactionTemplate(
                        new DataSourceTransactionManager(dataSource)
                );

        TransactionTemplate coordinatorTwoTransaction =
                new TransactionTemplate(
                        new DataSourceTransactionManager(dataSource)
                );

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch firstLockAcquired = new CountDownLatch(1);

        CountDownLatch releaseFirstTransaction =
                new CountDownLatch(1);

        CountDownLatch secondAttemptStarted =
                new CountDownLatch(1);

        CountDownLatch secondLockAcquired =
                new CountDownLatch(1);

        try {

            // Coordinator 1 acquires the lock and holds its transaction.
            Future<?> firstFuture = executor.submit(() ->
                    coordinatorOneTransaction.executeWithoutResult(status -> {

                        coordinatorOne.lockPart(uploadId, partNumber);

                        firstLockAcquired.countDown();

                        awaitLatch(releaseFirstTransaction);
                    })
            );

            assertTrue(
                    firstLockAcquired.await(5, TimeUnit.SECONDS),
                    "Coordinator 1 should acquire the advisory lock."
            );

            // Coordinator 2 attempts to acquire the same lock.
            Future<?> secondFuture = executor.submit(() -> {

                secondAttemptStarted.countDown();

                coordinatorTwoTransaction.executeWithoutResult(status -> {

                    coordinatorTwo.lockPart(uploadId, partNumber);

                    secondLockAcquired.countDown();
                });
            });

            assertTrue(
                    secondAttemptStarted.await(5, TimeUnit.SECONDS),
                    "Coordinator 2 should start its transaction."
            );

            /*
             * Coordinator 2 must remain blocked while coordinator 1
             * holds the transaction-scoped advisory lock.
             */
            assertFalse(
                    secondLockAcquired.await(500, TimeUnit.MILLISECONDS),
                    "Coordinator 2 must wait for coordinator 1."
            );

            // Coordinator 1 finishes, releasing its transaction lock.
            releaseFirstTransaction.countDown();

            // Coordinator 2 should now acquire the same lock.
            assertTrue(
                    secondLockAcquired.await(5, TimeUnit.SECONDS),
                    "Coordinator 2 should acquire the lock after release."
            );

            // Propagate any exceptions from either coordinator.
            firstFuture.get(5, TimeUnit.SECONDS);
            secondFuture.get(5, TimeUnit.SECONDS);

        } finally {

            // Prevent a failed assertion from leaving a thread blocked.
            releaseFirstTransaction.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Test executor should terminate."
            );
        }
    }

    /**
     * Waits for another test thread without silently ignoring interruption.
     */
    private static void awaitLatch(CountDownLatch latch) {

        try {

            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Timed out waiting for transaction release."
                );
            }

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Interrupted while waiting for transaction release.",
                    exception
            );
        }
    }
}