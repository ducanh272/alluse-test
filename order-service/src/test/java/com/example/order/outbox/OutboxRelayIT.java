package com.example.order.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.order.TestcontainersConfiguration;
import com.example.order.domain.Order;
import com.example.order.domain.OrderService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The scheduled relay (on by default) publishes a new order's outbox row to Kafka. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxRelayIT {

    private static final UUID PRODUCT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Autowired
    OrderService orderService;

    @Autowired
    ConsumerFactory<String, String> consumerFactory;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JsonMapper jsonMapper;

    @Test
    void createdOrderIsPublishedToKafkaAndMarkedPublished() {
        Order order = orderService.createOrder(PRODUCT_ID, 2);
        String orderId = order.getId().toString();

        Properties overrides = new Properties();
        overrides.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        List<ConsumerRecord<String, String>> received = new ArrayList<>();

        try (Consumer<String, String> consumer =
                     consumerFactory.createConsumer("outbox-relay-it-" + UUID.randomUUID(), null, null, overrides)) {
            consumer.subscribe(List.of("order-events"));
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(200)).forEach(received::add);
                assertThat(received).anyMatch(r -> orderId.equals(r.key()));
            });
        }

        ConsumerRecord<String, String> record =
                received.stream().filter(r -> orderId.equals(r.key())).findFirst().orElseThrow();
        // Compare parsed JSON: Postgres JSONB may reorder keys compared with what was written.
        JsonNode value = jsonMapper.readTree(record.value());
        assertThat(value.get("eventType").asString()).isEqualTo("OrderCreated");
        assertThat(value.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(value.get("orderId").asString()).isEqualTo(orderId);
        assertThat(value.get("productId").asString()).isEqualTo(PRODUCT_ID.toString());
        assertThat(value.get("quantity").asInt()).isEqualTo(2);
        assertThat(value.get("eventId").asString()).isNotBlank();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT published_at, attempts, event_id::text AS event_id FROM outbox WHERE aggregate_id = ?",
                    orderId);
            assertThat(row.get("published_at")).isNotNull();
            assertThat(row.get("attempts")).isEqualTo(0);
            assertThat(row.get("event_id")).isEqualTo(value.get("eventId").asString());
        });
    }
}
