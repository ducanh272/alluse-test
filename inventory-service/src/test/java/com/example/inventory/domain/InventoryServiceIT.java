package com.example.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.example.inventory.TestcontainersConfiguration;
import com.example.inventory.event.OrderCreatedEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Runs against real Postgres: the logic is mostly SQL, locks and constraints. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class InventoryServiceIT {

    private static final UUID IN_STOCK = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000001");
    private static final UUID OUT_OF_STOCK = UUID.fromString("aaaaaaaa-0000-0000-0000-000000000002");

    @Autowired
    InventoryService inventoryService;

    @Autowired
    JdbcTemplate jdbc;

    // A real bean that the rollback test makes throw after it has written the inbox row.
    @MockitoSpyBean
    ProcessedEventRepository processedEventRepository;

    @BeforeEach
    void resetData() {
        jdbc.execute("TRUNCATE inventory_reservations, processed_events, inventory");
        jdbc.update("INSERT INTO inventory (product_id, available_qty, reserved_qty) VALUES (?, 10, 0), (?, 0, 0)",
                IN_STOCK, OUT_OF_STOCK);
    }

    @Test
    void enoughStockReservesIt() {
        OrderCreatedEvent event = event(IN_STOCK, 3);

        inventoryService.reserve(event);

        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 7).containsEntry("reserved_qty", 3);
        assertThat(reservation(event.orderId()))
                .containsEntry("status", "RESERVED")
                .containsEntry("failure_reason", null)
                .containsEntry("quantity", 3);
        assertThat(processedEventIds()).containsExactly(event.eventId());
    }

    @Test
    void insufficientStockIsRecordedAsFailedAndStockIsUnchanged() {
        OrderCreatedEvent event = event(IN_STOCK, 11);

        inventoryService.reserve(event);

        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 10).containsEntry("reserved_qty", 0);
        assertThat(reservation(event.orderId()))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_reason", "INSUFFICIENT_STOCK");
        assertThat(processedEventIds()).containsExactly(event.eventId());
    }

    @Test
    void outOfStockProductIsRecordedAsFailed() {
        OrderCreatedEvent event = event(OUT_OF_STOCK, 1);

        inventoryService.reserve(event);

        assertThat(stock(OUT_OF_STOCK)).containsEntry("available_qty", 0).containsEntry("reserved_qty", 0);
        assertThat(reservation(event.orderId())).containsEntry("failure_reason", "INSUFFICIENT_STOCK");
    }

    @Test
    void unknownProductIsRecordedAsFailed() {
        OrderCreatedEvent event = event(UUID.randomUUID(), 1);

        inventoryService.reserve(event);

        assertThat(reservation(event.orderId()))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_reason", "UNKNOWN_PRODUCT");
        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 10);
    }

    @Test
    void sameEventTwiceHasTheEffectOfOnce() {
        OrderCreatedEvent event = event(IN_STOCK, 2);

        inventoryService.reserve(event);
        inventoryService.reserve(event);

        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 8).containsEntry("reserved_qty", 2);
        assertThat(count("inventory_reservations")).isEqualTo(1);
        assertThat(count("processed_events")).isEqualTo(1);
    }

    @Test
    void failureAfterInboxInsertRollsEverythingBackSoARetryWorks() {
        OrderCreatedEvent event = event(IN_STOCK, 2);
        doAnswer(call -> {
            call.callRealMethod();   // the processed_events INSERT really runs...
            throw new IllegalStateException("simulated DB failure");   // ...then the transaction fails
        }).when(processedEventRepository).markProcessed(any(), any(), any());

        assertThatThrownBy(() -> inventoryService.reserve(event))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated DB failure");

        assertThat(count("processed_events")).isZero();
        assertThat(count("inventory_reservations")).isZero();
        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 10);

        // A redelivery is not mistaken for a duplicate: it is applied normally.
        org.mockito.Mockito.reset(processedEventRepository);
        inventoryService.reserve(event);
        assertThat(reservation(event.orderId())).containsEntry("status", "RESERVED");
        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 8);
    }

    @Test
    void invalidEventIsRejectedAndWritesNothing() {
        OrderCreatedEvent zeroQuantity = event(IN_STOCK, 0);

        assertThatThrownBy(() -> inventoryService.reserve(zeroQuantity))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(count("processed_events")).isZero();
        assertThat(count("inventory_reservations")).isZero();
    }

    @Test
    void concurrentOrdersNeverOversell() throws Exception {
        // 10 units in stock, 15 parallel orders for 1 unit each: the row lock lets exactly 10 succeed.
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 15; i++) {
                results.add(pool.submit(() -> inventoryService.reserve(event(IN_STOCK, 1))));
            }
            for (Future<?> result : results) {
                result.get();
            }
        } finally {
            pool.shutdown();
        }

        assertThat(stock(IN_STOCK)).containsEntry("available_qty", 0).containsEntry("reserved_qty", 10);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM inventory_reservations WHERE status = 'RESERVED'", Integer.class))
                .isEqualTo(10);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM inventory_reservations WHERE status = 'FAILED'", Integer.class))
                .isEqualTo(5);
    }

    private static OrderCreatedEvent event(UUID productId, int quantity) {
        return new OrderCreatedEvent(UUID.randomUUID(), OrderCreatedEvent.TYPE, 1, Instant.now(),
                UUID.randomUUID(), productId, quantity);
    }

    private Map<String, Object> stock(UUID productId) {
        return jdbc.queryForMap("SELECT available_qty, reserved_qty FROM inventory WHERE product_id = ?", productId);
    }

    private Map<String, Object> reservation(UUID orderId) {
        return jdbc.queryForMap(
                "SELECT status, failure_reason, quantity FROM inventory_reservations WHERE order_id = ?", orderId);
    }

    private List<UUID> processedEventIds() {
        return jdbc.queryForList("SELECT event_id FROM processed_events", UUID.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
