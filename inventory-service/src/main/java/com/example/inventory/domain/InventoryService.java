package com.example.inventory.domain;

import com.example.inventory.event.OrderCreatedEvent;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryService {

    static final String CONSUMER_NAME = "inventory-service";

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private final ProcessedEventRepository processedEventRepository;
    private final InventoryRepository inventoryRepository;
    private final ReservationRepository reservationRepository;

    public InventoryService(ProcessedEventRepository processedEventRepository,
                            InventoryRepository inventoryRepository,
                            ReservationRepository reservationRepository) {
        this.processedEventRepository = processedEventRepository;
        this.inventoryRepository = inventoryRepository;
        this.reservationRepository = reservationRepository;
    }

    /**
     * Applies an OrderCreated event so that its effect happens exactly once, however many times
     * it is delivered. The inbox row and the stock change are one transaction: if anything
     * throws, both roll back and a retry starts from scratch.
     *
     * <p>Unknown products and insufficient stock are normal outcomes, saved as FAILED
     * reservations. Only invalid events and technical errors throw.
     *
     * @throws IllegalArgumentException if the event is missing required data
     */
    @Transactional
    public void reserve(OrderCreatedEvent event) {
        validate(event);

        if (!processedEventRepository.markProcessed(CONSUMER_NAME, event.eventId(), event.eventType())) {
            log.info("Event {} for order {} already processed, duplicate skipped",
                    event.eventId(), event.orderId());
            return;
        }

        Optional<Inventory> found = inventoryRepository.findByIdForUpdate(event.productId());
        Reservation reservation;
        if (found.isEmpty()) {
            reservation = Reservation.failed(event.orderId(), event.productId(), event.quantity(),
                    Reservation.UNKNOWN_PRODUCT);
        } else if (!found.get().canReserve(event.quantity())) {
            reservation = Reservation.failed(event.orderId(), event.productId(), event.quantity(),
                    Reservation.INSUFFICIENT_STOCK);
        } else {
            found.get().reserve(event.quantity());   // saved at commit by dirty checking
            reservation = Reservation.reserved(event.orderId(), event.productId(), event.quantity());
        }
        reservationRepository.save(reservation);

        log.info("Order {}: {} x{} of product {}{}", event.orderId(), reservation.getStatus(),
                event.quantity(), event.productId(),
                reservation.getFailureReason() == null ? "" : " (" + reservation.getFailureReason() + ")");
    }

    private static void validate(OrderCreatedEvent event) {
        if (event == null || event.eventId() == null || event.orderId() == null
                || event.productId() == null || event.eventType() == null) {
            throw new IllegalArgumentException("Event is missing required fields: " + event);
        }
        if (event.quantity() < 1) {
            throw new IllegalArgumentException("Event quantity must be at least 1: " + event);
        }
    }
}
