package com.example.order.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

class OutboxRelayTest {

    private static final String TOPIC = "order-events";

    private OutboxRepository repository;
    private KafkaTemplate<String, String> kafkaTemplate;
    private OutboxRelay relay;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(OutboxRepository.class);
        kafkaTemplate = mock(KafkaTemplate.class);
        relay = new OutboxRelay(repository, kafkaTemplate, 50, Duration.ofSeconds(1));
    }

    @Test
    void successfulSendMarksRowPublished() {
        OutboxEvent event = outboxEvent("order-1");
        when(repository.findUnpublishedBatch(anyInt())).thenReturn(List.of(event));
        when(kafkaTemplate.send(TOPIC, "order-1", event.getPayload())).thenReturn(sent(event));

        int published = relay.publishPending();

        assertThat(published).isEqualTo(1);
        assertThat(event.getPublishedAt()).isNotNull();
        assertThat(event.getAttempts()).isZero();
        assertThat(event.getLastError()).isNull();
    }

    @Test
    void failedSendRecordsTheErrorAndStopsTheBatch() {
        OutboxEvent first = outboxEvent("order-1");
        OutboxEvent second = outboxEvent("order-2");
        OutboxEvent third = outboxEvent("order-3");
        when(repository.findUnpublishedBatch(anyInt())).thenReturn(List.of(first, second, third));
        when(kafkaTemplate.send(TOPIC, "order-1", first.getPayload())).thenReturn(sent(first));
        when(kafkaTemplate.send(TOPIC, "order-2", second.getPayload()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        int published = relay.publishPending();

        assertThat(published).isEqualTo(1);
        assertThat(first.getPublishedAt()).isNotNull();

        assertThat(second.getPublishedAt()).isNull();
        assertThat(second.getAttempts()).isEqualTo(1);
        assertThat(second.getLastError()).contains("broker down");

        // The row after the failed one is not sent, so it can't overtake it.
        assertThat(third.getPublishedAt()).isNull();
        assertThat(third.getAttempts()).isZero();
        verify(kafkaTemplate, never()).send(TOPIC, "order-3", third.getPayload());
    }

    @Test
    void sendThatThrowsImmediatelyIsTreatedAsAFailure() {
        // KafkaTemplate.send itself throws when it can't fetch topic metadata within max.block.ms.
        OutboxEvent event = outboxEvent("order-1");
        when(repository.findUnpublishedBatch(anyInt())).thenReturn(List.of(event));
        when(kafkaTemplate.send(TOPIC, "order-1", event.getPayload()))
                .thenThrow(new org.apache.kafka.common.errors.TimeoutException("metadata timeout"));

        assertThat(relay.publishPending()).isZero();
        assertThat(event.getPublishedAt()).isNull();
        assertThat(event.getAttempts()).isEqualTo(1);
        assertThat(event.getLastError()).contains("metadata timeout");
    }

    @Test
    void emptyBatchSendsNothing() {
        when(repository.findUnpublishedBatch(50)).thenReturn(List.of());

        assertThat(relay.publishPending()).isZero();
        verifyNoMoreInteractions(kafkaTemplate);
    }

    private static OutboxEvent outboxEvent(String aggregateId) {
        return new OutboxEvent(UUID.randomUUID(), "Order", aggregateId, "OrderCreated", TOPIC,
                "{\"orderId\":\"" + aggregateId + "\"}");
    }

    private static CompletableFuture<SendResult<String, String>> sent(OutboxEvent event) {
        var record = new ProducerRecord<>(event.getTopic(), event.getAggregateId(), event.getPayload());
        var metadata = new RecordMetadata(new TopicPartition(TOPIC, 0), 0L, 0, 0L, 0, 0);
        return CompletableFuture.completedFuture(new SendResult<>(record, metadata));
    }
}
