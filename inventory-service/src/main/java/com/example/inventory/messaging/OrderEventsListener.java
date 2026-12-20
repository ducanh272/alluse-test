package com.example.inventory.messaging;

import com.example.inventory.domain.InventoryService;
import com.example.inventory.event.OrderCreatedEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads {@code order-events} and hands OrderCreated events to {@link InventoryService}.
 *
 * <p>Deliberately not {@code @Transactional}: the transaction lives in
 * {@code InventoryService.reserve}, which has committed by the time this method returns. Only
 * then is the offset committed (ack-mode: record). A crash in between means the event is
 * delivered again, and the processed_events table turns that into a no-op.
 *
 * <p>Exceptions are handled by the error handler in {@code KafkaConsumerConfig}: bad JSON and
 * invalid events go straight to the DLT, other errors are retried first.
 */
@Component
public class OrderEventsListener {

    private static final Logger log = LoggerFactory.getLogger(OrderEventsListener.class);

    private final InventoryService inventoryService;
    private final JsonMapper jsonMapper;

    public OrderEventsListener(InventoryService inventoryService, JsonMapper jsonMapper) {
        this.inventoryService = inventoryService;
        this.jsonMapper = jsonMapper;
    }

    @KafkaListener(topics = "order-events")
    public void onMessage(ConsumerRecord<String, String> record) {
        if (record.value() == null) {
            throw new IllegalArgumentException("Record with key " + record.key() + " has no value");
        }

        // Throws JacksonException (not retried) if the value is not valid JSON.
        JsonNode json = jsonMapper.readTree(record.value());
        String eventType = json.path("eventType").asString("");
        if (!OrderCreatedEvent.TYPE.equals(eventType)) {
            log.info("Skipping event type '{}' at {}-{} offset {}",
                    eventType, record.topic(), record.partition(), record.offset());
            return;
        }

        OrderCreatedEvent event = jsonMapper.treeToValue(json, OrderCreatedEvent.class);
        log.debug("Received event {} for order {} from {}-{} offset {}", event.eventId(),
                event.orderId(), record.topic(), record.partition(), record.offset());
        inventoryService.reserve(event);
    }
}
