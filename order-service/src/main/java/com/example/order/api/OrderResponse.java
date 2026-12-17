package com.example.order.api;

import com.example.order.domain.Order;
import com.example.order.domain.OrderStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        UUID productId,
        int quantity,
        OrderStatus status,
        Instant createdAt) {

    static OrderResponse from(Order order) {
        return new OrderResponse(order.getId(), order.getProductId(), order.getQuantity(),
                order.getStatus(), order.getCreatedAt());
    }
}
