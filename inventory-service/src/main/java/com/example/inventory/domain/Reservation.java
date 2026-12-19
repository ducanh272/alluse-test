package com.example.inventory.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** The outcome of one order's stock request: reserved, or failed with a reason. */
@Entity
@Table(name = "inventory_reservations")
public class Reservation {

    public static final String UNKNOWN_PRODUCT = "UNKNOWN_PRODUCT";
    public static final String INSUFFICIENT_STOCK = "INSUFFICIENT_STOCK";

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false, updatable = false)
    private UUID orderId;

    @Column(name = "product_id", nullable = false, updatable = false)
    private UUID productId;

    @Column(nullable = false, updatable = false)
    private int quantity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ReservationStatus status;

    @Column(name = "failure_reason", length = 64)
    private String failureReason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Reservation() {
        // for JPA
    }

    public static Reservation reserved(UUID orderId, UUID productId, int quantity) {
        return new Reservation(orderId, productId, quantity, ReservationStatus.RESERVED, null);
    }

    public static Reservation failed(UUID orderId, UUID productId, int quantity, String reason) {
        return new Reservation(orderId, productId, quantity, ReservationStatus.FAILED, reason);
    }

    private Reservation(UUID orderId, UUID productId, int quantity, ReservationStatus status,
                        String failureReason) {
        this.id = UUID.randomUUID();
        this.orderId = orderId;
        this.productId = productId;
        this.quantity = quantity;
        this.status = status;
        this.failureReason = failureReason;
        this.createdAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public UUID getProductId() {
        return productId;
    }

    public int getQuantity() {
        return quantity;
    }

    public ReservationStatus getStatus() {
        return status;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
