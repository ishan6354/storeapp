package com.stranger.application.ai.rag.service;

import org.junit.jupiter.api.Test;

import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RagRetrievalAdmissionServiceFailureTest {

    private RagRetrievalAdmissionService createService(
            StringRedisTemplate redisTemplate,
            TaskScheduler scheduler
    ) {

        return new RagRetrievalAdmissionService(
                redisTemplate,
                scheduler,
                1,
                2,
                Duration.ofSeconds(90),
                Duration.ofSeconds(20)
        );
    }

    private void simulateRedisFailure(
            StringRedisTemplate redisTemplate
    ) {

        doAnswer(invocation -> {
            throw new RedisConnectionFailureException(
                    "Simulated Redis connection failure."
            );
        }).when(redisTemplate).execute(
                any(RedisScript.class),
                anyList(),
                any(Object[].class)
        );
    }

    @Test
    void shouldRejectRequestWhenRedisIsUnavailableDuringAcquisition() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        TaskScheduler scheduler = mock(TaskScheduler.class);

        simulateRedisFailure(redisTemplate);

        RagRetrievalAdmissionService service =
                createService(redisTemplate, scheduler);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> service.execute(
                        UUID.randomUUID(),
                        () -> "should-not-execute"
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        verifyNoInteractions(scheduler);
    }

    @Test
    void shouldRejectRequestWhenRedisReturnsInvalidAdmissionResult() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        TaskScheduler scheduler = mock(TaskScheduler.class);

        doReturn(List.of("invalid", "result"))
                .when(redisTemplate)
                .execute(
                        any(RedisScript.class),
                        anyList(),
                        any(Object[].class)
                );

        RagRetrievalAdmissionService service =
                createService(redisTemplate, scheduler);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> service.execute(
                        UUID.randomUUID(),
                        () -> "should-not-execute"
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        verifyNoInteractions(scheduler);
    }

    @Test
    void shouldRejectCompletedOperationWhenLeaseRenewalFails() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        TaskScheduler scheduler = mock(TaskScheduler.class);

        ScheduledFuture<?> renewalFuture =
                mock(ScheduledFuture.class);

        AtomicInteger redisCalls = new AtomicInteger();

        AtomicReference<Runnable> renewalTask =
                new AtomicReference<>();

        /*
         * First Redis call: acquisition succeeds.
         * Subsequent calls: renewal and release fail.
         */
        doAnswer(invocation -> {

            if (redisCalls.incrementAndGet() == 1) {
                return List.of(1L, 0L);
            }

            throw new RedisConnectionFailureException(
                    "Simulated Redis failure during lease renewal."
            );

        }).when(redisTemplate).execute(
                any(RedisScript.class),
                anyList(),
                any(Object[].class)
        );

        when(scheduler.scheduleAtFixedRate(
                any(Runnable.class),
                any(Instant.class),
                any(Duration.class)
        )).thenAnswer(invocation -> {

            renewalTask.set(invocation.getArgument(0));

            return renewalFuture;
        });

        RagRetrievalAdmissionService service =
                createService(redisTemplate, scheduler);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> service.execute(
                        UUID.randomUUID(),
                        () -> {

                            Runnable task = renewalTask.get();

                            assertNotNull(task);

                            // Simulate a failed scheduled renewal.
                            task.run();

                            return "retrieval-completed";
                        }
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        verify(renewalFuture).cancel(false);
    }
    @Test
    void shouldRejectCompletedOperationWhenLeaseRenewalReportsLostLease() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        TaskScheduler scheduler = mock(TaskScheduler.class);

        ScheduledFuture<?> renewalFuture =
                mock(ScheduledFuture.class);

        AtomicInteger redisCalls = new AtomicInteger();

        AtomicReference<Runnable> renewalTask =
                new AtomicReference<>();

        doAnswer(invocation -> {

            int call = redisCalls.incrementAndGet();

            // Acquisition succeeds.
            if (call == 1) {
                return List.of(1L, 0L);
            }

            // Renewal reports that the lease no longer exists.
            if (call == 2) {
                return 0L;
            }

            // Release succeeds.
            return 1L;

        }).when(redisTemplate).execute(
                any(RedisScript.class),
                anyList(),
                any(Object[].class)
        );

        when(scheduler.scheduleAtFixedRate(
                any(Runnable.class),
                any(Instant.class),
                any(Duration.class)
        )).thenAnswer(invocation -> {

            renewalTask.set(invocation.getArgument(0));

            return renewalFuture;
        });

        RagRetrievalAdmissionService service =
                createService(redisTemplate, scheduler);

        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> service.execute(
                        UUID.randomUUID(),
                        () -> {

                            Runnable task = renewalTask.get();

                            assertNotNull(task);

                            // Simulate Redis reporting lost lease ownership.
                            task.run();

                            return "retrieval-completed";
                        }
                )
        );

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getStatusCode()
        );

        assertEquals(3, redisCalls.get());

        verify(renewalFuture).cancel(false);
    }


    @Test
    void shouldNotReplaceSuccessfulResultWhenLeaseReleaseFails() {

        StringRedisTemplate redisTemplate =
                mock(StringRedisTemplate.class);

        TaskScheduler scheduler = mock(TaskScheduler.class);

        ScheduledFuture<?> renewalFuture =
                mock(ScheduledFuture.class);

        AtomicInteger redisCalls = new AtomicInteger();

        doAnswer(invocation -> {

            int call = redisCalls.incrementAndGet();

            // First Redis call: acquisition succeeds.
            if (call == 1) {
                return List.of(1L, 0L);
            }

            // Second Redis call: final lease validation succeeds.
            if (call == 2) {
                return 1L;
            }

            // Third Redis call: release fails.
            throw new RedisConnectionFailureException(
                    "Simulated Redis release failure."
            );

        }).when(redisTemplate).execute(
                any(RedisScript.class),
                anyList(),
                any(Object[].class)
        );

        when(scheduler.scheduleAtFixedRate(
                any(Runnable.class),
                any(Instant.class),
                any(Duration.class)
        )).thenAnswer(invocation -> renewalFuture);

        RagRetrievalAdmissionService service =
                createService(redisTemplate, scheduler);

        String result = service.execute(
                UUID.randomUUID(),
                () -> "retrieval-completed"
        );

        assertEquals("retrieval-completed", result);

        verify(renewalFuture).cancel(false);
    }
}