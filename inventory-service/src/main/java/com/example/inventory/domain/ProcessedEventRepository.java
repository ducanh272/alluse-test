package com.example.inventory.domain;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The inbox: records which events this consumer has already applied.
 *
 * <p>This uses plain SQL, not JPA. JPA's {@code save()} on an existing key silently merges
 * instead of failing, so a duplicate would go unnoticed. {@code ON CONFLICT DO NOTHING} plus the
 * affected row count tells us reliably whether the event is new. If two copies of an event are
 * processed at once, the second INSERT waits for the first transaction and then inserts nothing.
 */
@Component
public class ProcessedEventRepository {

    private final JdbcTemplate jdbc;

    public ProcessedEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the event in the current transaction (JdbcTemplate joins the JPA transaction).
     *
     * @return {@code true} if this is the first time the event is seen, {@code false} if it was
     *         already processed
     */
    public boolean markProcessed(String consumerName, UUID eventId, String eventType) {
        int inserted = jdbc.update("""
                INSERT INTO processed_events (consumer_name, event_id, event_type)
                VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""",
                consumerName, eventId, eventType);
        return inserted == 1;
    }
}
