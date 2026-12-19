package com.example.inventory.event;

import java.time.Instant;
import java.util.UUID;

/**
 * The OrderCreated event read from the {@code order-events} topic. This is the Inventory
 * Service's own copy of the JSON contract; it shares no code with the Order Service.
 * Unknown JSON fields are ignored, so the producer can add fields without breaking this.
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
}
