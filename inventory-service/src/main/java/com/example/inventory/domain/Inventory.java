package com.example.inventory.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.util.UUID;

/** Stock for one product. Rows are created by the seed migration, not by the application. */
@Entity
@Table(name = "inventory")
public class Inventory {

    @Id
    @Column(name = "product_id")
    private UUID productId;

    @Column(name = "available_qty", nullable = false)
    private int availableQty;

    @Column(name = "reserved_qty", nullable = false)
    private int reservedQty;

    @Version
    private Long version;

    protected Inventory() {
        // for JPA
    }

    public boolean canReserve(int quantity) {
        return availableQty >= quantity;
    }

    /** Moves stock from available to reserved. Call {@link #canReserve} first. */
    public void reserve(int quantity) {
        if (!canReserve(quantity)) {
            throw new IllegalStateException("Not enough stock for product " + productId);
        }
        availableQty -= quantity;
        reservedQty += quantity;
    }

    public UUID getProductId() {
        return productId;
    }

    public int getAvailableQty() {
        return availableQty;
    }

    public int getReservedQty() {
        return reservedQty;
    }

    public Long getVersion() {
        return version;
    }
}
