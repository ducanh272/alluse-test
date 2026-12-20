package com.example.inventory.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.example.inventory.TestcontainersConfiguration;
import com.example.inventory.domain.ProcessedEventRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Sends real messages to order-events and checks what the running listener does with them.
 * Other tests may have left messages on the topic, so every assertion looks only at the
 * order or key this test sent.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OrderEventsListenerIT {

    private static final String TOPIC = "order-events";
    private static final String DLT = "order-events.DLT";
    private static final UUID PRODUCT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    ConsumerFactory<String, String> consumerFactory;

    @Autowired
    JdbcTemplate jdbc;

    // Real behaviour unless a test stubs it; used to simulate a database failure.
    @MockitoSpyBean
    ProcessedEventRepository processedEventRepository;

    private Consumer<String, String> dltConsumer;

    @BeforeEach
    void setUp() {
        // Other test classes share this database and may have replaced the seeded products.
        jdbc.update("""
                INSERT INTO inventory (product_id, available_qty, reserved_qty) VALUES (?, 1000, 0)
                ON CONFLICT (product_id) DO UPDATE SET available_qty = 1000""", PRODUCT);

        Properties overrides = new Properties();
        overrides.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        dltConsumer = consumerFactory.createConsumer("dlt-reader-" + UUID.randomUUID(), null, null, overrides);
        dltConsumer.subscribe(List.of(DLT));
    }

    @AfterEach
    void closeDltConsumer() {
        dltConsumer.close();
    }

    @Test
    void validEventCreatesReservation() {
        UUID orderId = UUID.randomUUID();

        send(orderId.toString(), orderCreated(UUID.randomUUID(), orderId, 2));

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(reservationStatuses(orderId)).containsExactly("RESERVED"));
    }

    @Test
    void duplicateEventGivesOneReservation() {
        UUID orderId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String json = orderCreated(eventId, orderId, 1);

        send(orderId.toString(), json);
        send(orderId.toString(), json);
        // A marker sent after both copies, on the same partition (same key): once it is
        // processed, both copies of the event have been processed too.
        UUID markerEvent = UUID.randomUUID();
        send(orderId.toString(), orderCreatedForOtherOrder(markerEvent));

        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(isProcessed(markerEvent)).isTrue());
        assertThat(reservationStatuses(orderId)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?",
                Integer.class, eventId)).isEqualTo(1);
    }

    @Test
    void malformedMessageGoesToDltAndLaterMessagesAreStillProcessed() {
        String poisonKey = "poison-" + UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        send(poisonKey, "not-json");
        // Same key as the poison message, so it lands on the same partition behind it.
        UUID eventId = UUID.randomUUID();
        send(poisonKey, orderCreated(eventId, orderId, 1));

        ConsumerRecord<String, String> dead = awaitDltRecord(poisonKey);
        assertThat(dead.value()).isEqualTo("not-json");
        assertThat(header(dead, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN)).contains("jackson");

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(reservationStatuses(orderId)).containsExactly("RESERVED"));
    }

    @Test
    void invalidEventGoesToDltWithoutRetries() {
        String key = UUID.randomUUID().toString();
        String zeroQuantity = orderCreated(UUID.randomUUID(), UUID.fromString(key), 0);

        send(key, zeroQuantity);

        ConsumerRecord<String, String> dead = awaitDltRecord(key);
        assertThat(header(dead, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN))
                .isEqualTo(IllegalArgumentException.class.getName());
    }

    @Test
    void transientFailureIsRetriedThreeTimesThenSentToDlt() {
        UUID eventId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(call -> {
            calls.incrementAndGet();
            throw new TransientDataAccessResourceException("simulated: database unavailable");
        }).when(processedEventRepository).markProcessed(any(), eq(eventId), any());

        send(orderId.toString(), orderCreated(eventId, orderId, 1));

        ConsumerRecord<String, String> dead = awaitDltRecord(orderId.toString());
        assertThat(header(dead, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN))
                .isEqualTo(TransientDataAccessResourceException.class.getName());
        assertThat(calls).hasValue(4);   // the first attempt + 3 retries
        assertThat(reservationStatuses(orderId)).isEmpty();
    }

    private void send(String key, String value) {
        kafkaTemplate.send(TOPIC, key, value).join();
    }

    private ConsumerRecord<String, String> awaitDltRecord(String key) {
        List<ConsumerRecord<String, String>> received = new ArrayList<>();
        await().atMost(TIMEOUT).untilAsserted(() -> {
            dltConsumer.poll(Duration.ofMillis(200)).forEach(received::add);
            assertThat(received).anyMatch(r -> key.equals(r.key()));
        });
        return received.stream().filter(r -> key.equals(r.key())).findFirst().orElseThrow();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private List<String> reservationStatuses(UUID orderId) {
        return jdbc.queryForList("SELECT status FROM inventory_reservations WHERE order_id = ?",
                String.class, orderId);
    }

    private boolean isProcessed(UUID eventId) {
        return jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?",
                Integer.class, eventId) == 1;
    }

    private static String orderCreatedForOtherOrder(UUID eventId) {
        return orderCreated(eventId, UUID.randomUUID(), 1);
    }

    private static String orderCreated(UUID eventId, UUID orderId, int quantity) {
        return """
                {"eventId":"%s","eventType":"OrderCreated","schemaVersion":1,
                 "occurredAt":"2026-12-16T10:15:30Z","orderId":"%s","productId":"%s","quantity":%d}"""
                .formatted(eventId, orderId, PRODUCT, quantity);
    }
}
