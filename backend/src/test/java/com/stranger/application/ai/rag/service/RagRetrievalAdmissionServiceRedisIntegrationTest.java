package com.stranger.application.ai.rag.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.server.ResponseStatusException;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class RagRetrievalAdmissionServiceRedisIntegrationTest {

    private static final String LEASES_KEY =
            "storeapp:rag-admission:v1:{rag-admission}:leases";

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            ).withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redisTemplate;

    private ThreadPoolTaskScheduler scheduler;

    private RagRetrievalAdmissionService admissionService;

    private RagRetrievalAdmissionService secondCoordinatorService;

    @BeforeEach
    void setUp() {

        RedisStandaloneConfiguration configuration =
                new RedisStandaloneConfiguration(
                        REDIS.getHost(),
                        REDIS.getFirstMappedPort()
                );

        connectionFactory =
                new LettuceConnectionFactory(configuration);

        connectionFactory.afterPropertiesSet();
        connectionFactory.start();

        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();

        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("rag-admission-test-");
        scheduler.initialize();

        admissionService = createService();

        // Simulate another StoreApp coordinator using the same Redis.
        secondCoordinatorService = createService();
    }

    private RagRetrievalAdmissionService createService() {

        return new RagRetrievalAdmissionService(
                redisTemplate,
                scheduler,
                1,
                2,
                Duration.ofMillis(900),
                Duration.ofMillis(150)
        );
    }

    @AfterEach
    void tearDown() {

        if (redisTemplate != null) {
            redisTemplate.delete(LEASES_KEY);
        }

        if (scheduler != null) {
            scheduler.shutdown();
        }

        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @Test
    void shouldReleaseLeaseAfterSuccessfulOperation() {

        UUID ownerId = UUID.randomUUID();

        assertEquals(
                "completed",
                admissionService.execute(
                        ownerId,
                        () -> "completed"
                )
        );

        // The same user can immediately acquire another lease.
        assertEquals(
                "second-request",
                admissionService.execute(
                        ownerId,
                        () -> "second-request"
                )
        );
    }

    @Test
    void shouldReleaseLeaseWhenOperationFails() {

        UUID ownerId = UUID.randomUUID();

        assertThrows(
                IllegalStateException.class,
                () -> admissionService.execute(
                        ownerId,
                        () -> {
                            throw new IllegalStateException("Test failure");
                        }
                )
        );

        // Failure must not leave the user permanently blocked.
        assertEquals(
                "completed",
                admissionService.execute(
                        ownerId,
                        () -> "completed"
                )
        );
    }

    @Test
    void shouldEnforcePerUserLimitAcrossCoordinatorInstances()
            throws Exception {

        UUID ownerId = UUID.randomUUID();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ExecutorService executor = Executors.newSingleThreadExecutor();

        Future<String> firstRequest = executor.submit(() ->
                admissionService.execute(
                        ownerId,
                        () -> {
                            started.countDown();
                            awaitRelease(release);
                            return "completed";
                        }
                )
        );

        try {

            assertTrue(started.await(5, TimeUnit.SECONDS));

            ResponseStatusException exception = assertThrows(
                    ResponseStatusException.class,
                    () -> secondCoordinatorService.execute(
                            ownerId,
                            () -> "should-not-run"
                    )
            );

            assertEquals(429, exception.getStatusCode().value());

        } finally {

            release.countDown();
            shutdownExecutor(executor);
        }

        assertEquals("completed", firstRequest.get(5, TimeUnit.SECONDS));
    }

    @Test
    void shouldEnforceGlobalConcurrencyLimit() throws Exception {

        UUID firstOwner = UUID.randomUUID();
        UUID secondOwner = UUID.randomUUID();
        UUID thirdOwner = UUID.randomUUID();

        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        Future<String> first = null;
        Future<String> second = null;

        try {

            first = executor.submit(() ->
                    runBlocked(firstOwner, started, release)
            );

            second = executor.submit(() ->
                    secondCoordinatorService.execute(
                            secondOwner,
                            () -> {
                                started.countDown();
                                awaitRelease(release);
                                return "second";
                            }
                    )
            );

            assertTrue(started.await(5, TimeUnit.SECONDS));

            ResponseStatusException exception = assertThrows(
                    ResponseStatusException.class,
                    () -> admissionService.execute(
                            thirdOwner,
                            () -> "should-not-run"
                    )
            );

            assertEquals(429, exception.getStatusCode().value());

        } finally {

            release.countDown();
            shutdownExecutor(executor);
        }

        assertEquals("completed", first.get(5, TimeUnit.SECONDS));
        assertEquals("second", second.get(5, TimeUnit.SECONDS));
    }

    @Test
    void shouldRenewLeaseDuringLongRunningOperation()
            throws Exception {

        UUID ownerId = UUID.randomUUID();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ExecutorService executor = Executors.newSingleThreadExecutor();

        Future<String> firstRequest = executor.submit(() ->
                admissionService.execute(
                        ownerId,
                        () -> {
                            started.countDown();
                            awaitRelease(release);
                            return "completed";
                        }
                )
        );

        try {

            assertTrue(started.await(5, TimeUnit.SECONDS));

            // Longer than the initial 900 ms lease.
            Thread.sleep(1200);

            // The renewal task must have kept the lease active.
            ResponseStatusException exception = assertThrows(
                    ResponseStatusException.class,
                    () -> secondCoordinatorService.execute(
                            ownerId,
                            () -> "should-not-run"
                    )
            );

            assertEquals(429, exception.getStatusCode().value());

        } finally {

            release.countDown();
            shutdownExecutor(executor);
        }

        assertEquals("completed", firstRequest.get(5, TimeUnit.SECONDS));
    }

    @Test
    void shouldRemoveExpiredLeasesBeforeAdmission() {

        UUID ownerId = UUID.randomUUID();

        // Simulate an abandoned lease whose expiration has passed.
        redisTemplate.opsForZSet().add(
                LEASES_KEY,
                ownerId + "|expired-test-token",
                Instant.now().minusSeconds(60).toEpochMilli()
        );

        assertEquals(
                "completed",
                admissionService.execute(
                        ownerId,
                        () -> "completed"
                )
        );
    }

    private String runBlocked(
            UUID ownerId,
            CountDownLatch started,
            CountDownLatch release
    ) {

        return admissionService.execute(
                ownerId,
                () -> {
                    started.countDown();
                    awaitRelease(release);
                    return "completed";
                }
        );
    }

    private void awaitRelease(CountDownLatch release) {

        try {

            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Timed out waiting to release test operation."
                );
            }

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Test operation was interrupted.",
                    exception
            );
        }
    }

    private void shutdownExecutor(ExecutorService executor)
            throws InterruptedException {

        executor.shutdown();

        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {

            executor.shutdownNow();

            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Test executor did not terminate."
                );
            }
        }
    }
}