package com.stranger.application.ai.usage.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Consumes AI usage lifecycle events from the shared Redis Stream.
 *
 * Both coordinators use the same consumer group.
 *
 * Every coordinator instance receives a distinct consumer name.
 *
 * Redis pending messages are reclaimed after the configured idle
 * interval so an instance failure cannot permanently strand events.
 *
 * Messages are acknowledged only after PostgreSQL persistence returns
 * successfully from its transaction.
 */
@Component
public class AiUsageReservationStreamConsumer {

    private static final Logger LOGGER =
            LoggerFactory.getLogger(
                    AiUsageReservationStreamConsumer.class
            );

    private static final String STREAM_KEY =
            "storeapp:ai-usage:v1:events";

    private final StringRedisTemplate redisTemplate;

    private final AiUsageReservationEventPersistenceService persistenceService;

    private final String groupName;

    private final String consumerName =
            "coordinator-" + UUID.randomUUID();

    private final int batchSize;

    private final Duration claimIdleTime;
    private volatile String pendingScanCursor = "0-0";

    private volatile boolean groupReady;

    public AiUsageReservationStreamConsumer(
            StringRedisTemplate redisTemplate,
            AiUsageReservationEventPersistenceService persistenceService,

            @Value(
                    "${storeapp.ai.usage-accounting.stream.group:"
                            + "storeapp-ai-usage-postgres-v1}"
            )
            String groupName,

            @Value(
                    "${storeapp.ai.usage-accounting.stream.batch-size:100}"
            )
            int batchSize,

            @Value(
                    "${storeapp.ai.usage-accounting.stream.claim-idle-ms:30000}"
            )
            long claimIdleMillis
    ) {

        if (groupName == null || groupName.isBlank()) {
            throw new IllegalArgumentException(
                    "AI usage Redis consumer group cannot be empty."
            );
        }

        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException(
                    "AI usage Redis consumer batch size must be between 1 and 1000."
            );
        }

        if (claimIdleMillis <= 0) {
            throw new IllegalArgumentException(
                    "AI usage Redis pending-message idle time must be positive."
            );
        }

        this.redisTemplate = redisTemplate;
        this.persistenceService = persistenceService;
        this.groupName = groupName;
        this.batchSize = batchSize;
        this.claimIdleTime = Duration.ofMillis(claimIdleMillis);
    }

    /**
     * Polls the Redis Stream periodically.
     *
     * This method is independently executed on both coordinators.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.usage-accounting.stream.poll-delay-ms:500}"
    )
    public void poll() {

        try {

            if (!ensureConsumerGroup()) {
                return;
            }

            reclaimPendingMessages();

            readNewMessages();

        } catch (Exception exception) {

            String message = exception.getMessage();

            if (message != null
                    && message.toUpperCase().contains("NOGROUP")) {
                groupReady = false;
            }

            LOGGER.error(
                    "AI usage Redis Stream polling failed. "
                            + "The messages have not been acknowledged.",
                    exception
            );
        }
    }

    /**
     * Creates the consumer group from 0-0.
     *
     * Starting from 0-0 ensures events written before the first
     * coordinator starts are not skipped.
     *
     * Redis creates the stream itself when Python writes its first event.
     * Until then, group creation is retried on later polls.
     */
    private boolean ensureConsumerGroup() {

        if (groupReady) {
            return true;
        }

        try {

            redisTemplate.opsForStream().createGroup(
                    STREAM_KEY,
                    ReadOffset.from("0-0"),
                    groupName
            );

            groupReady = true;

            LOGGER.info(
                    "Created AI usage Redis consumer group '{}' from 0-0.",
                    groupName
            );

            return true;

        } catch (DataAccessException exception) {

            String message = exceptionChain(exception).toUpperCase();

            if (message.contains("BUSYGROUP")) {

                // Another coordinator already created the shared group.
                groupReady = true;
                return true;
            }

            if (message.contains("NOGROUP")
                    || message.contains("REQUIRES THE KEY TO EXIST")
                    || message.contains("NO SUCH KEY")) {

                // The Python accounting service has not written an event yet.
                return false;
            }

            throw exception;
        }
    }

    /**
     * Reclaims messages that have remained pending longer than
     * the configured minimum idle duration.
     *
     * Scan the pending-entry list in bounded pages. Advancing
     * the cursor prevents repeatedly failing earlier messages
     * from starving later pending messages.
     */
    private void reclaimPendingMessages() {

        PendingMessages pendingMessages =
                redisTemplate.opsForStream().pending(
                        STREAM_KEY,
                        groupName,
                        Range.rightUnbounded(
                                Range.Bound.exclusive(pendingScanCursor)
                        ),
                        batchSize
                );

        String lastScannedId = null;

        for (PendingMessage pendingMessage : pendingMessages) {

            lastScannedId = pendingMessage.getId().getValue();

            if (pendingMessage.getElapsedTimeSinceLastDelivery()
                    .compareTo(claimIdleTime) < 0) {

                continue;
            }

            List<MapRecord<String, Object, Object>> claimed =
                    redisTemplate.opsForStream().claim(
                            STREAM_KEY,
                            groupName,
                            consumerName,
                            claimIdleTime,
                            pendingMessage.getId()
                    );

            processRecords(claimed);
        }

        pendingScanCursor = lastScannedId == null
                ? "0-0"
                : lastScannedId;
    }
    /**
     * Reads messages not yet delivered to any consumer in the group.
     */
    private void readNewMessages() {

        List<MapRecord<String, Object, Object>> records =
                redisTemplate.opsForStream().read(
                        Consumer.from(groupName, consumerName),
                        StreamReadOptions.empty().count(batchSize),
                        StreamOffset.create(
                                STREAM_KEY,
                                ReadOffset.lastConsumed()
                        )
                );

        processRecords(records);
    }

    /**
     * Persists each message and acknowledges it only after
     * the persistence service's transaction has committed.
     */
    private void processRecords(
            List<MapRecord<String, Object, Object>> records
    ) {

        if (records == null || records.isEmpty()) {
            return;
        }

        for (MapRecord<String, Object, Object> record : records) {

            try {

                /*
                 * This call crosses a Spring service boundary.
                 *
                 * Its @Transactional method commits before it returns.
                 */
                Map<String, String> fields = new java.util.HashMap<>();

                record.getValue().forEach((key, value) -> {
                    if (key != null && value != null) {
                        fields.put(key.toString(), value.toString());
                    }
                });

                persistenceService.persist(fields);

                Long acknowledged =
                        redisTemplate.opsForStream().acknowledge(
                                STREAM_KEY,
                                groupName,
                                record.getId()
                        );

                if (acknowledged == null || acknowledged != 1L) {

                    LOGGER.warn(
                            "AI usage event {} was persisted but Redis "
                                    + "did not confirm acknowledgement. "
                                    + "It can safely be redelivered.",
                            record.getId()
                    );

                } else {

                    LOGGER.debug(
                            "Persisted and acknowledged AI usage event {}.",
                            record.getId()
                    );
                }

            } catch (Exception exception) {

                /*
                 * Do not acknowledge failed messages.
                 *
                 * They remain in the pending-entry list and can be
                 * reclaimed after claimIdleTime.
                 */
                LOGGER.error(
                        "Failed to persist AI usage event {}. "
                                + "The event remains pending.",
                        record.getId(),
                        exception
                );
            }
        }
    }

    private static String exceptionChain(Throwable throwable) {

        StringBuilder result = new StringBuilder();

        Throwable current = throwable;

        while (current != null) {

            if (current.getMessage() != null) {
                result.append(current.getMessage()).append(' ');
            }

            current = current.getCause();
        }

        return result.toString();
    }
}