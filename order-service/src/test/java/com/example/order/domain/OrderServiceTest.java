package com.example.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.order.outbox.OutboxEvent;
import com.example.order.outbox.OutboxRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final UUID PRODUCT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Mock
    OrderRepository orderRepository;

    @Mock
    OutboxRepository outboxRepository;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(orderRepository, outboxRepository, jsonMapper);
        when(orderRepository.save(any(Order.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void createOrderSavesOrderWithCreatedStatus() {
        Order order = orderService.createOrder(PRODUCT_ID, 2);

        assertThat(order.getId()).isNotNull();
        assertThat(order.getProductId()).isEqualTo(PRODUCT_ID);
        assertThat(order.getQuantity()).isEqualTo(2);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CREATED);
    }

    @Test
    void createOrderWritesOrderCreatedOutboxEvent() {
        Order order = orderService.createOrder(PRODUCT_ID, 2);

        ArgumentCaptor<OutboxEvent> saved = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(saved.capture());
        OutboxEvent outboxEvent = saved.getValue();

        assertThat(outboxEvent.getEventId()).isNotNull();
        assertThat(outboxEvent.getAggregateType()).isEqualTo("Order");
        assertThat(outboxEvent.getAggregateId()).isEqualTo(order.getId().toString());
        assertThat(outboxEvent.getEventType()).isEqualTo("OrderCreated");
        assertThat(outboxEvent.getTopic()).isEqualTo("order-events");
        assertThat(outboxEvent.getPublishedAt()).isNull();
        assertThat(outboxEvent.getAttempts()).isZero();
    }

    @Test
    void outboxPayloadMatchesTheEventContract() {
        Order order = orderService.createOrder(PRODUCT_ID, 2);

        ArgumentCaptor<OutboxEvent> saved = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(saved.capture());
        JsonNode payload = jsonMapper.readTree(saved.getValue().getPayload());

        assertThat(payload.get("eventId").asString()).isEqualTo(saved.getValue().getEventId().toString());
        assertThat(payload.get("eventType").asString()).isEqualTo("OrderCreated");
        assertThat(payload.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(payload.get("orderId").asString()).isEqualTo(order.getId().toString());
        assertThat(payload.get("productId").asString()).isEqualTo(PRODUCT_ID.toString());
        assertThat(payload.get("quantity").asInt()).isEqualTo(2);
        // Dates must be ISO-8601 strings, as in the contract, not numeric timestamps.
        assertThat(payload.get("occurredAt").isString()).isTrue();
    }
}
