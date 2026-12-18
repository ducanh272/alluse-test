package com.example.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.example.order.TestcontainersConfiguration;
import com.example.order.outbox.OutboxRepository;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** If writing the outbox row fails, the order must not be saved either. */
// Relay off: these tests check rows before anything publishes them.
@SpringBootTest(properties = "outbox.relay.enabled=false")
@Import(TestcontainersConfiguration.class)
class OrderAtomicityIT {

    @MockitoBean
    OutboxRepository outboxRepository;

    @Autowired
    OrderService orderService;

    @Autowired
    EntityManager entityManager;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void cleanTables() {
        jdbc.execute("TRUNCATE orders, outbox");
    }

    @Test
    void orderIsRolledBackWhenOutboxInsertFails() {
        when(outboxRepository.save(any())).thenAnswer(call -> {
            // Hibernate normally delays the orders INSERT until commit. Flushing here sends it to
            // the database first, so the test proves a real rollback, not just a skipped insert.
            entityManager.flush();
            throw new IllegalStateException("simulated outbox failure");
        });

        assertThatThrownBy(() -> orderService.createOrder(UUID.randomUUID(), 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated outbox failure");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders", Integer.class)).isZero();
    }
}
