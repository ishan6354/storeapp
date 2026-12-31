package com.stranger.application.ai.usage.service;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(AiUsageReservationEventPersistenceService.class)
class AiUsageReservationEventPersistenceServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_usage_event_test")
                    .withUsername("test")
                    .withPassword("test");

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

    private Map<String, String> newReservationEvent() {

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
                "usage-" + UUID.randomUUID() + "@example.test",
                "integration-test-password-hash"
        );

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

    private Map<String, String> eventWithStatus(
            Map<String, String> original,
            String status,
            long occurredAtOffset
    ) {

        Map<String, String> event = new HashMap<>(original);

        long createdAt = Long.parseLong(
                original.get("created_at_ms")
        );

        event.put("event_type", status);

        event.put(
                "occurred_at_ms",
                Long.toString(createdAt + occurredAtOffset)
        );

        if ("SETTLED".equals(status)) {

            event.put("actual_input_tokens", "84");
            event.put("actual_output_tokens", "0");
            event.put("actual_total_tokens", "84");
            event.put("provider_request_id", "test-request-123");

        } else {

            event.put("actual_input_tokens", "");
            event.put("actual_output_tokens", "");
            event.put("actual_total_tokens", "");
            event.put("provider_request_id", "");
        }

        return event;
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

    private String persistedProviderRequestId(
            Map<String, String> event
    ) {

        return jdbcTemplate.queryForObject(
                """
                SELECT provider_request_id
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

    @Test
    void shouldHandleSettlementBeforeReservationAndDuplicateDelivery() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> settled =
                eventWithStatus(reserved, "SETTLED", 2000);

        // Simulate two coordinators processing the events out of order.
        persistenceService.persist(settled);
        persistenceService.persist(reserved);

        // Simulate Redis redelivery of the settled event.
        persistenceService.persist(settled);

        assertEquals("SETTLED", persistedStatus(reserved));
        assertEquals(1, usageEventCount(reserved));

        assertEquals(
                84L,
                jdbcTemplate.queryForObject(
                        """
                        SELECT total_tokens
                        FROM ai_usage_events
                        WHERE reservation_id = ?
                        """,
                        Long.class,
                        UUID.fromString(reserved.get("reservation_id"))
                )
        );
    }

    @Test
    void shouldAllowLateSettlementAfterUncertainState() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> uncertain =
                eventWithStatus(reserved, "UNCERTAIN", 1000);

        Map<String, String> settled =
                eventWithStatus(reserved, "SETTLED", 2000);

        persistenceService.persist(reserved);
        persistenceService.persist(uncertain);

        assertEquals("UNCERTAIN", persistedStatus(reserved));

        persistenceService.persist(settled);

        assertEquals("SETTLED", persistedStatus(reserved));
        assertEquals(1, usageEventCount(reserved));
    }

    @Test
    void shouldPersistProviderRequestIdFromUncertainEvent() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> uncertain =
                eventWithStatus(reserved, "UNCERTAIN", 1000);

        uncertain.put(
                "provider_request_id",
                "uncertain-provider-request-123"
        );

        persistenceService.persist(reserved);
        persistenceService.persist(uncertain);

        assertEquals("UNCERTAIN", persistedStatus(reserved));

        assertEquals(
                "uncertain-provider-request-123",
                persistedProviderRequestId(reserved)
        );

        assertEquals(0, usageEventCount(reserved));
    }

    @Test
    void shouldPreserveProviderRequestIdWhenLaterUncertainEventHasNoId() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> uncertainWithId =
                eventWithStatus(reserved, "UNCERTAIN", 1000);

        uncertainWithId.put(
                "provider_request_id",
                "uncertain-provider-request-456"
        );

        Map<String, String> uncertainWithoutId =
                eventWithStatus(reserved, "UNCERTAIN", 2000);

        persistenceService.persist(reserved);
        persistenceService.persist(uncertainWithId);
        persistenceService.persist(uncertainWithoutId);

        assertEquals("UNCERTAIN", persistedStatus(reserved));

        assertEquals(
                "uncertain-provider-request-456",
                persistedProviderRequestId(reserved)
        );

        assertEquals(0, usageEventCount(reserved));
    }

    @Test
    void shouldNotOverwriteProviderRequestIdWithConflictingUncertainEvent() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> firstUncertain =
                eventWithStatus(reserved, "UNCERTAIN", 1000);

        firstUncertain.put(
                "provider_request_id",
                "original-provider-request-123"
        );

        Map<String, String> conflictingUncertain =
                eventWithStatus(reserved, "UNCERTAIN", 2000);

        conflictingUncertain.put(
                "provider_request_id",
                "different-provider-request-456"
        );

        persistenceService.persist(reserved);
        persistenceService.persist(firstUncertain);
        persistenceService.persist(conflictingUncertain);

        assertEquals("UNCERTAIN", persistedStatus(reserved));

        assertEquals(
                "original-provider-request-123",
                persistedProviderRequestId(reserved)
        );

        assertEquals(0, usageEventCount(reserved));
    }

    @Test
    void shouldPersistReleasedReservationWithoutUsageEvent() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> released =
                eventWithStatus(reserved, "RELEASED", 1000);

        persistenceService.persist(reserved);
        persistenceService.persist(released);
        persistenceService.persist(reserved);

        assertEquals("RELEASED", persistedStatus(reserved));
        assertEquals(0, usageEventCount(reserved));
    }

    @Test
    void shouldNotDowngradeSettledReservationWhenOlderUncertainEventArrives() {

        Map<String, String> reserved = newReservationEvent();

        Map<String, String> settled =
                eventWithStatus(reserved, "SETTLED", 2000);

        Map<String, String> uncertain =
                eventWithStatus(reserved, "UNCERTAIN", 1000);

        persistenceService.persist(settled);
        persistenceService.persist(uncertain);

        assertEquals("SETTLED", persistedStatus(reserved));
        assertEquals(1, usageEventCount(reserved));
    }
}