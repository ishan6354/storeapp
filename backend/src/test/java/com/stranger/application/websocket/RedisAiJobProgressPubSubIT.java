package com.stranger.application.websocket;

import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.websocket.dto.AiJobProgressEvent;
import com.stranger.application.websocket.dto.AiJobProgressEventType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/**
 * Integration test for AI job progress Redis Pub/Sub.
 *
 * Simulates two independent StoreApp coordinators.
 *
 * Verifies that one AI job progress event published to Redis
 * reaches both coordinators and is forwarded to their local
 * STOMP messaging templates.
 */
@EnabledIfSystemProperty(
        named = "storeapp.redis.integration",
        matches = "true"
)
class RedisAiJobProgressPubSubIT {

    private static final String REDIS_HOST = "localhost";
    private static final int REDIS_PORT = 6380;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    private LettuceConnectionFactory publisherConnectionFactory;
    private LettuceConnectionFactory coordinatorAConnectionFactory;
    private LettuceConnectionFactory coordinatorBConnectionFactory;

    private StringRedisTemplate redisTemplate;

    private RedisMessageListenerContainer coordinatorAContainer;
    private RedisMessageListenerContainer coordinatorBContainer;


    @BeforeEach
    void setUp() {

        // Create an independent Redis connection for publishing.
        publisherConnectionFactory = createConnectionFactory();

        // Each simulated coordinator gets its own Redis connection.
        coordinatorAConnectionFactory = createConnectionFactory();
        coordinatorBConnectionFactory = createConnectionFactory();

        // Configure the actual Redis publisher.
        redisTemplate = new StringRedisTemplate(
                publisherConnectionFactory
        );

        redisTemplate.afterPropertiesSet();
    }


    @Test
    void shouldBroadcastAiJobProgressToBothCoordinators()
            throws InterruptedException {

        // Give this test a unique AI job ID.
        UUID jobId = UUID.randomUUID();

        // Create an AI job progress event.
        AiJobProgressEvent event = new AiJobProgressEvent(
                jobId,
                AiJobProgressEventType.PROGRESS_UPDATED,
                AiJobStatus.RUNNING,
                50,
                "Processing image.",
                Instant.now()
        );

        String expectedDestination =
                "/topic/ai-jobs/" + jobId;


        // -------------------------------------------------
        // Simulate coordinator A's local WebSocket broker.
        // -------------------------------------------------

        SimpMessagingTemplate coordinatorABroker =
                mock(SimpMessagingTemplate.class);

        AiJobProgressPublisher coordinatorAProgressPublisher =
                new AiJobProgressPublisher(coordinatorABroker);

        RedisAiJobProgressSubscriber coordinatorASubscriber =
                new RedisAiJobProgressSubscriber(
                        jsonMapper,
                        coordinatorAProgressPublisher
                );


        // -------------------------------------------------
        // Simulate coordinator B's local WebSocket broker.
        // -------------------------------------------------

        SimpMessagingTemplate coordinatorBBroker =
                mock(SimpMessagingTemplate.class);

        AiJobProgressPublisher coordinatorBProgressPublisher =
                new AiJobProgressPublisher(coordinatorBBroker);

        RedisAiJobProgressSubscriber coordinatorBSubscriber =
                new RedisAiJobProgressSubscriber(
                        jsonMapper,
                        coordinatorBProgressPublisher
                );


        // Use separate latches to confirm delivery to both coordinators.
        CountDownLatch coordinatorADelivery = new CountDownLatch(1);
        CountDownLatch coordinatorBDelivery = new CountDownLatch(1);


        // Signal when coordinator A forwards the event to its local broker.
        doAnswer(invocation -> {
            coordinatorADelivery.countDown();
            return null;
        }).when(coordinatorABroker).convertAndSend(
                anyString(),
                any(AiJobProgressEvent.class)
        );


        // Signal when coordinator B forwards the event to its local broker.
        doAnswer(invocation -> {
            coordinatorBDelivery.countDown();
            return null;
        }).when(coordinatorBBroker).convertAndSend(
                anyString(),
                any(AiJobProgressEvent.class)
        );


        // Start two independent Redis listener containers.
        coordinatorAContainer = createListenerContainer(
                coordinatorAConnectionFactory,
                coordinatorASubscriber
        );

        coordinatorBContainer = createListenerContainer(
                coordinatorBConnectionFactory,
                coordinatorBSubscriber
        );


        // Create the real Redis publisher.
        RedisAiJobProgressPublisher publisher =
                new RedisAiJobProgressPublisher(
                        redisTemplate,
                        jsonMapper
                );


        // Publish exactly one event to the AI progress Redis channel.
        publisher.publish(event);


        // Wait until both independent coordinators receive the event.
        assertTrue(
                coordinatorADelivery.await(5, TimeUnit.SECONDS),
                "Coordinator A did not receive the AI job progress event."
        );

        assertTrue(
                coordinatorBDelivery.await(5, TimeUnit.SECONDS),
                "Coordinator B did not receive the AI job progress event."
        );


        // Verify that both coordinators forwarded the correct event
        // to their own local WebSocket destination.
        verify(coordinatorABroker).convertAndSend(
                expectedDestination,
                event
        );

        verify(coordinatorBBroker).convertAndSend(
                expectedDestination,
                event
        );
    }


    // Create and initialize an independent Redis connection factory.
    private LettuceConnectionFactory createConnectionFactory() {

        RedisStandaloneConfiguration configuration =
                new RedisStandaloneConfiguration(
                        REDIS_HOST,
                        REDIS_PORT
                );

        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(configuration);

        factory.afterPropertiesSet();
        factory.start();

        return factory;
    }


    // Register one coordinator's subscriber with its own listener container.
    private RedisMessageListenerContainer createListenerContainer(
            LettuceConnectionFactory connectionFactory,
            RedisAiJobProgressSubscriber subscriber
    ) {

        RedisMessageListenerContainer container =
                new RedisMessageListenerContainer();

        container.setConnectionFactory(connectionFactory);

        // Subscribe to the AI job progress Redis channel.
        container.addMessageListener(
                subscriber,
                new ChannelTopic(RedisAiJobProgressPublisher.CHANNEL)
        );

        container.afterPropertiesSet();

        // Start the listener and establish its Redis subscription.
        container.start();

        return container;
    }


    @AfterEach
    void tearDown() throws Exception {

        // Stop subscribers before closing their Redis connections.
        if (coordinatorAContainer != null) {
            coordinatorAContainer.stop();
            coordinatorAContainer.destroy();
        }

        if (coordinatorBContainer != null) {
            coordinatorBContainer.stop();
            coordinatorBContainer.destroy();
        }

        // Release all three Redis connection factories.
        destroyConnectionFactory(coordinatorAConnectionFactory);
        destroyConnectionFactory(coordinatorBConnectionFactory);
        destroyConnectionFactory(publisherConnectionFactory);
    }


    // Safely release an initialized Redis connection factory.
    private void destroyConnectionFactory(
            LettuceConnectionFactory factory
    ) {

        if (factory != null) {
            factory.stop();
            factory.destroy();
        }
    }
}