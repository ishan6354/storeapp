package com.stranger.application.ai.usage.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(AiUsageReservationEventPersistenceService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiUsageReservationStreamConsumerIntegrationTest {

    private static final String STREAM_KEY =
            "storeapp:ai-usage:v1:events";

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_usage_consumer_test")
                    .withUsername("test")
                    .withPassword("test");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            )
                    .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {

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
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AiUsageReservationEventPersistenceService persistenceService;

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redisTemplate;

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
    }

    @AfterEach
    void tearDown() {

        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    private UUID createOwner() {

        UUID ownerId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash,
                    role,
                    enabled,
                    created_at,
                    updated_at
                )
                VALUES (?, ?, ?, 'USER', TRUE, NOW(), NOW())
                """,
                ownerId,
                "consumer-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );

        return ownerId;
    }

    private Map<String, String> createReservationEvent() {

        UUID ownerId = createOwner();

        long now = System.currentTimeMillis();

        Map<String, String> event = new HashMap<>();

        event.put("event_type", "RESERVED");
        event.put("reservation_id", UUID.randomUUID().toString());
        event.put("idempotency_key", UUID.randomUUID().toString());

        event.put("owner_id", ownerId.toString());
        event.put("operation_id", UUID.randomUUID().toString());
        event.put("operation_type", "DOCUMENT_INDEXING");

        event.put("ai_job_id", "");
        event.put("index_version_id", "");
        event.put("job_attempt_number", "");

        event.put("provider", "OPENAI");
        event.put("model", "test-model");
        event.put("usage_family", "EMBEDDING");

        event.put("provider_attempt_number", "1");
        event.put("reserved_tokens", "100");

        event.put("actual_input_tokens", "");
        event.put("actual_output_tokens", "");
        event.put("actual_total_tokens", "");
        event.put("provider_request_id", "");

        event.put("created_at_ms", Long.toString(now));
        event.put("expires_at_ms", Long.toString(now + 180_000));
        event.put("occurred_at_ms", Long.toString(now + 10));

        return event;
    }

    private Map<String, String> settledEvent(
            Map<String, String> original
    ) {

        Map<String, String> event = new HashMap<>(original);

        event.put("event_type", "SETTLED");
        event.put("actual_input_tokens", "84");
        event.put("actual_output_tokens", "0");
        event.put("actual_total_tokens", "84");
        event.put("provider_request_id", "consumer-test-request");

        event.put(
                "occurred_at_ms",
                Long.toString(
                        Long.parseLong(original.get("created_at_ms")) + 1000
                )
        );

        return event;
    }

    private AiUsageReservationStreamConsumer newConsumer(
            String groupName,
            long claimIdleMillis
    ) {
        return newConsumer(groupName, 100, claimIdleMillis);
    }

    private AiUsageReservationStreamConsumer newConsumer(
            String groupName,
            int batchSize,
            long claimIdleMillis
    ) {
        return new AiUsageReservationStreamConsumer(
                redisTemplate,
                persistenceService,
                groupName,
                batchSize,
                claimIdleMillis
        );
    }
    private String persistedStatus(Map<String, String> event) {

        return jdbcTemplate.queryForObject(
                """
                SELECT status
                FROM ai_usage_reservations
                WHERE id = ?
                """,
                String.class,
                UUID.fromString(event.get("reservation_id"))
        );
    }

    private int usageEventCount(Map<String, String> event) {

        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_usage_events
                WHERE reservation_id = ?
                """,
                Integer.class,
                UUID.fromString(event.get("reservation_id"))
        );
    }

    private boolean hasPendingMessages(String groupName) {

        PendingMessages pending =
                redisTemplate.opsForStream().pending(
                        STREAM_KEY,
                        groupName,
                        Range.unbounded(),
                        100
                );

        return pending.iterator().hasNext();
    }

    @Test
    void shouldConsumePersistAndAcknowledgeExistingStreamEvents() {

        String group = "usage-test-" + UUID.randomUUID();

        Map<String, String> reserved = createReservationEvent();
        Map<String, String> settled = settledEvent(reserved);

        redisTemplate.opsForStream().add(STREAM_KEY, reserved);
        redisTemplate.opsForStream().add(STREAM_KEY, settled);

        AiUsageReservationStreamConsumer consumer =
                newConsumer(group, 1000);

        consumer.poll();

        assertEquals("SETTLED", persistedStatus(reserved));
        assertEquals(1, usageEventCount(reserved));

        assertFalse(
                hasPendingMessages(group),
                "Successfully persisted events must be acknowledged."
        );

        // A second poll must not create another usage event.
        consumer.poll();

        assertEquals(1, usageEventCount(reserved));
    }

    @Test
    void shouldRecoverMessagePendingForFailedCoordinator() throws InterruptedException {

        String group = "usage-recovery-test-" + UUID.randomUUID();

        Map<String, String> reserved = createReservationEvent();

        redisTemplate.opsForStream().add(STREAM_KEY, reserved);

        // Create the shared group before another coordinator reads.
        redisTemplate.opsForStream().createGroup(
                STREAM_KEY,
                ReadOffset.from("0-0"),
                group
        );

        // Simulate delivery to a coordinator that subsequently crashes.
        redisTemplate.opsForStream().read(
                Consumer.from(group, "failed-coordinator"),
                StreamReadOptions.empty().count(10),
                StreamOffset.create(
                        STREAM_KEY,
                        ReadOffset.lastConsumed()
                )
        );

        assertTrue(
                hasPendingMessages(group),
                "The simulated failed delivery must remain pending."
        );

        // Give the pending message enough idle time to be reclaimed.
        Thread.sleep(50);

        AiUsageReservationStreamConsumer recoveringConsumer =
                newConsumer(group, 1);

        recoveringConsumer.poll();

        assertEquals("RESERVED", persistedStatus(reserved));

        assertFalse(
                hasPendingMessages(group),
                "The recovering coordinator must acknowledge "
                        + "the message after PostgreSQL persistence."
        );

        assertEquals(0, usageEventCount(reserved));
    }
    @Test
    void shouldContinueScanningPendingMessagesAfterRepeatedFailuresInFirstPage()
            throws InterruptedException {

        String group = "usage-pagination-test-" + UUID.randomUUID();

        List<RecordId> createdRecordIds = new ArrayList<>();
        boolean groupCreated = false;

        try {
            RecordId sentinelId = redisTemplate.opsForStream().add(
                    STREAM_KEY,
                    Map.of("event_type", "SENTINEL")
            );

            assertNotNull(sentinelId);
            createdRecordIds.add(sentinelId);

            redisTemplate.opsForStream().createGroup(
                    STREAM_KEY,
                    ReadOffset.from(sentinelId.getValue()),
                    group
            );

            groupCreated = true;

            for (int index = 0; index < 2; index++) {

                RecordId invalidId = redisTemplate.opsForStream().add(
                        STREAM_KEY,
                        Map.of("event_type", "INVALID")
                );

                assertNotNull(invalidId);
                createdRecordIds.add(invalidId);
            }

            Map<String, String> reserved = createReservationEvent();

            RecordId targetRecordId =
                    redisTemplate.opsForStream().add(STREAM_KEY, reserved);

            assertNotNull(targetRecordId);
            createdRecordIds.add(targetRecordId);

            var delivered = redisTemplate.opsForStream().read(
                    Consumer.from(group, "failed-coordinator"),
                    StreamReadOptions.empty().count(10),
                    StreamOffset.create(
                            STREAM_KEY,
                            ReadOffset.lastConsumed()
                    )
            );

            assertNotNull(delivered);
            assertEquals(3, delivered.size());

            Thread.sleep(50);

            AiUsageReservationStreamConsumer recoveringConsumer =
                    newConsumer(group, 2, 1);

            recoveringConsumer.poll();

            Thread.sleep(50);

            recoveringConsumer.poll();

            assertEquals(
                    "RESERVED",
                    persistedStatus(reserved),
                    "A later valid message must not be starved."
            );

            PendingMessages targetPending =
                    redisTemplate.opsForStream().pending(
                            STREAM_KEY,
                            group,
                            Range.closed(
                                    targetRecordId.getValue(),
                                    targetRecordId.getValue()
                            ),
                            1
                    );

            assertFalse(
                    targetPending.iterator().hasNext(),
                    "The successfully persisted message must be acknowledged."
            );

        } finally {

            try {
                if (groupCreated) {
                    redisTemplate.opsForStream().destroyGroup(
                            STREAM_KEY,
                            group
                    );
                }
            } finally {
                if (!createdRecordIds.isEmpty()) {
                    redisTemplate.opsForStream().delete(
                            STREAM_KEY,
                            createdRecordIds.toArray(new RecordId[0])
                    );
                }
            }
        }
    }

}