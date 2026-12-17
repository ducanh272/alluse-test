package com.example.order.event;

import com.example.order.domain.Order;
import java.time.Instant;
import java.util.UUID;

/**
 * The OrderCreated event published to the {@code order-events} topic. Its JSON form is the
 * contract with the Inventory Service, which defines its own copy of this record.
 */
public record OrderCreatedEvent(
        UUID eventId,
        String eventType,
        int schemaVersion,
        Instant occurredAt,
        UUID orderId,
        UUID productId,
        int quantity) {

    public static final String TYPE = "OrderCreated";
    public static final int SCHEMA_VERSION = 1;

    public static OrderCreatedEvent from(Order order) {
        return new OrderCreatedEvent(
                UUID.randomUUID(),
                TYPE,
                SCHEMA_VERSION,
                order.getCreatedAt(),
                order.getId(),
                order.getProductId(),
                order.getQuantity());
    }
}
