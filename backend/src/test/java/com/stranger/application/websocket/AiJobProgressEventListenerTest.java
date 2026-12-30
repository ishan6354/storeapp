package com.stranger.application.websocket;

import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.websocket.dto.AiJobProgressEvent;
import com.stranger.application.websocket.dto.AiJobProgressEventType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.*;


/**
 * Tests transactional AI job progress event delivery.
 *
 * Verifies:
 *
 * 1. Events are published after successful transaction commits.
 * 2. Events are not published after transaction rollbacks.
 *
 * Uses Spring's transaction management infrastructure
 * with a lightweight test transaction manager.
 */
class AiJobProgressEventListenerTest {

    private AnnotationConfigApplicationContext context;

    private RedisAiJobProgressPublisher redisPublisher;

    private TransactionTemplate transactionTemplate;


    @BeforeEach
    void setUp() {

        // Start a lightweight Spring application context.
        context = new AnnotationConfigApplicationContext(
                TestConfiguration.class
        );

        // Retrieve the mocked Redis publisher.
        redisPublisher = context.getBean(
                RedisAiJobProgressPublisher.class
        );

        // Obtain Spring's transaction template.
        transactionTemplate = new TransactionTemplate(
                context.getBean(PlatformTransactionManager.class)
        );
    }


    // ============================================================
    // 1. PUBLISH EVENT AFTER SUCCESSFUL COMMIT
    // ============================================================

    @Test
    void shouldPublishEventAfterTransactionCommit() {

        AiJobProgressEvent event = createEvent();

        // Publish the event inside a Spring-managed transaction.
        transactionTemplate.executeWithoutResult(status -> {

            context.publishEvent(event);

            // The event must not reach Redis before commit.
            verifyNoInteractions(redisPublisher);
        });

        // TransactionTemplate returns after transaction completion.
        // The AFTER_COMMIT listener should now have published it.
        verify(redisPublisher).publish(event);
    }


    // ============================================================
    // 2. DO NOT PUBLISH EVENT AFTER ROLLBACK
    // ============================================================

    @Test
    void shouldNotPublishEventAfterTransactionRollback() {

        AiJobProgressEvent event = createEvent();

        // Publish the event inside a Spring-managed transaction.
        transactionTemplate.executeWithoutResult(status -> {

            context.publishEvent(event);

            // No notification should be sent before completion.
            verifyNoInteractions(redisPublisher);

            // Explicitly mark the transaction for rollback.
            status.setRollbackOnly();
        });

        // The AFTER_COMMIT listener must not publish the event.
        verifyNoInteractions(redisPublisher);
    }


    // ============================================================
    // 3. CREATE TEST EVENT
    // ============================================================

    private AiJobProgressEvent createEvent() {

        return new AiJobProgressEvent(
                UUID.randomUUID(),
                AiJobProgressEventType.PROGRESS_UPDATED,
                AiJobStatus.RUNNING,
                50,
                "Processing image.",
                Instant.now()
        );
    }


    // ============================================================
    // 4. CLEANUP
    // ============================================================

    @AfterEach
    void tearDown() {

        if (context != null) {
            context.close();
        }
    }


    // ============================================================
    // 5. TEST SPRING CONFIGURATION
    // ============================================================

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import(AiJobProgressEventListener.class)
    static class TestConfiguration {

        // Supply a mocked Redis publisher.
        @Bean
        RedisAiJobProgressPublisher redisPublisher() {

            return mock(RedisAiJobProgressPublisher.class);
        }

        // Supply a lightweight transaction manager.
        @Bean
        PlatformTransactionManager transactionManager() {

            return new TestTransactionManager();
        }
    }


    // ============================================================
    // 6. TEST TRANSACTION MANAGER
    // ============================================================

    static class TestTransactionManager
            extends AbstractPlatformTransactionManager {

        // Create a transaction representation.
        @Override
        protected Object doGetTransaction() {

            return new Object();
        }

        // Begin the simulated transaction.
        @Override
        protected void doBegin(
                Object transaction,
                TransactionDefinition definition
        ) {
            // No database connection is needed.
        }

        // Simulate a successful commit.
        @Override
        protected void doCommit(
                DefaultTransactionStatus status
        ) {
            // Spring handles transaction synchronization callbacks.
        }

        // Simulate a rollback.
        @Override
        protected void doRollback(
                DefaultTransactionStatus status
        ) {
            // Spring handles rollback completion callbacks.
        }
    }
}