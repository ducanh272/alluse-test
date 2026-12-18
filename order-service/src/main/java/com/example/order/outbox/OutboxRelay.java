package com.example.order.outbox;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes unpublished outbox rows to Kafka, oldest first, and marks each one as published.
 *
 * <p>Delivery is at-least-once: if the send succeeds but the commit fails, the row is sent again
 * on the next run. The consumer's processed_events table makes that duplicate harmless.
 *
 * <p>Set {@code outbox.relay.enabled=false} to turn the relay off (some tests do).
 */
@Component
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final int batchSize;
    private final Duration sendTimeout;

    public OutboxRelay(OutboxRepository outboxRepository,
                       KafkaTemplate<String, String> kafkaTemplate,
                       @Value("${outbox.relay.batch-size:50}") int batchSize,
                       @Value("${outbox.relay.send-timeout:15s}") Duration sendTimeout) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
    }

    /**
     * Sends one batch. The row locks are held until this method returns, so the producer timeouts
     * in application.yml are kept short. On the first failure the batch stops: publishing later
     * rows would let a newer event for the same order overtake the failed one.
     *
     * @return the number of rows published
     */
    @Scheduled(fixedDelayString = "${outbox.relay.fixed-delay:1000}")
    @Transactional
    public int publishPending() {
        List<OutboxEvent> batch = outboxRepository.findUnpublishedBatch(batchSize);
        int published = 0;
        for (OutboxEvent event : batch) {
            try {
                RecordMetadata metadata = kafkaTemplate
                        .send(event.getTopic(), event.getAggregateId(), event.getPayload())
                        .get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS)
                        .getRecordMetadata();
                event.markPublished(Instant.now());
                published++;
                log.info("Published outbox event {} ({}) to {}-{} at offset {}",
                        event.getEventId(), event.getEventType(),
                        metadata.topic(), metadata.partition(), metadata.offset());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                recordFailure(event, e);
                break;
            } catch (Exception e) {
                // Not rethrown: the transaction must commit so the attempts count and the rows
                // already published in this batch are saved.
                recordFailure(event, e);
                break;
            }
        }
        return published;
    }

    private void recordFailure(OutboxEvent event, Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        // Spring wraps Kafka's error ("Send failed"); the root cause says what actually went wrong.
        Throwable root = rootCause(cause);
        String error = root == cause ? cause.toString() : cause.getClass().getName() + " <- " + root;
        event.recordFailure(error);
        log.warn("Failed to publish outbox event {} (attempt {}); stopping this batch: {}",
                event.getEventId(), event.getAttempts(), error);
    }

    private static Throwable rootCause(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }
}
