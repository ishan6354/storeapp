package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;
import com.stranger.application.websocket.dto.UploadProgressEventType;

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


@EnabledIfSystemProperty(
        named = "storeapp.redis.integration",
        matches = "true"
)
class RedisUploadProgressPubSubIT {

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
    void shouldBroadcastUploadProgressToBothCoordinators()
            throws InterruptedException {

        // Give this test a unique upload ID.
        UUID uploadId = UUID.randomUUID();

        // Create an upload-progress event.
        UploadProgressEvent event = new UploadProgressEvent(
                uploadId,
                UploadProgressEventType.PART_RECEIVED,
                1,
                1,
                3,
                2,
                2,
                "First part received successfully.",
                Instant.now()
        );

        String expectedDestination =
                "/topic/uploads/" + uploadId;


        // -------------------------------------------------
        // Simulate coordinator A's local WebSocket broker.
        // -------------------------------------------------

        SimpMessagingTemplate coordinatorABroker =
                mock(SimpMessagingTemplate.class);

        UploadProgressPublisher coordinatorAProgressPublisher =
                new UploadProgressPublisher(coordinatorABroker);

        RedisUploadProgressSubscriber coordinatorASubscriber =
                new RedisUploadProgressSubscriber(
                        jsonMapper,
                        coordinatorAProgressPublisher
                );


        // -------------------------------------------------
        // Simulate coordinator B's local WebSocket broker.
        // -------------------------------------------------

        SimpMessagingTemplate coordinatorBBroker =
                mock(SimpMessagingTemplate.class);

        UploadProgressPublisher coordinatorBProgressPublisher =
                new UploadProgressPublisher(coordinatorBBroker);

        RedisUploadProgressSubscriber coordinatorBSubscriber =
                new RedisUploadProgressSubscriber(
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
                any(UploadProgressEvent.class)
        );


        // Signal when coordinator B forwards the event to its local broker.
        doAnswer(invocation -> {
            coordinatorBDelivery.countDown();
            return null;
        }).when(coordinatorBBroker).convertAndSend(
                anyString(),
                any(UploadProgressEvent.class)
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
        RedisUploadProgressPublisher publisher =
                new RedisUploadProgressPublisher(
                        redisTemplate,
                        jsonMapper
                );


        // Publish exactly one event to the Redis channel.
        publisher.publish(event);


        // Wait until both independent coordinators receive the event.
        assertTrue(
                coordinatorADelivery.await(5, TimeUnit.SECONDS),
                "Coordinator A did not receive the upload-progress event."
        );

        assertTrue(
                coordinatorBDelivery.await(5, TimeUnit.SECONDS),
                "Coordinator B did not receive the upload-progress event."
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
            RedisUploadProgressSubscriber subscriber
    ) {

        RedisMessageListenerContainer container =
                new RedisMessageListenerContainer();

        container.setConnectionFactory(connectionFactory);

        // Subscribe to the same Redis channel used by Storeapp.
        container.addMessageListener(
                subscriber,
                new ChannelTopic(RedisUploadProgressPublisher.CHANNEL)
        );

        container.afterPropertiesSet();

        // Start the listener. Spring guarantees that registered listeners
        // are subscribed when start() returns.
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