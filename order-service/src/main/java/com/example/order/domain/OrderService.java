package com.example.order.domain;

import com.example.order.event.OrderCreatedEvent;
import com.example.order.outbox.OutboxEvent;
import com.example.order.outbox.OutboxRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class OrderService {

    static final String AGGREGATE_TYPE = "Order";
    static final String TOPIC = "order-events";

    private final OrderRepository orderRepository;
    private final OutboxRepository outboxRepository;
    private final JsonMapper jsonMapper;

    public OrderService(OrderRepository orderRepository, OutboxRepository outboxRepository,
                        JsonMapper jsonMapper) {
        this.orderRepository = orderRepository;
        this.outboxRepository = outboxRepository;
        this.jsonMapper = jsonMapper;
    }

    /**
     * Saves the order and its OrderCreated outbox row in one transaction: either both are
     * committed or neither is. Nothing is sent to Kafka here; the outbox relay does that later.
     */
    @Transactional
    public Order createOrder(UUID productId, int quantity) {
        Order order = orderRepository.save(Order.create(productId, quantity));

        OrderCreatedEvent event = OrderCreatedEvent.from(order);
        outboxRepository.save(new OutboxEvent(
                event.eventId(),
                AGGREGATE_TYPE,
                order.getId().toString(),
                event.eventType(),
                TOPIC,
                jsonMapper.writeValueAsString(event)));

        return order;
    }

    @Transactional(readOnly = true)
    public Optional<Order> findOrder(UUID id) {
        return orderRepository.findById(id);
    }
}
