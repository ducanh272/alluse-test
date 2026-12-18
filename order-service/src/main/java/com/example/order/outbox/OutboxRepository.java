package com.example.order.outbox;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * The oldest unpublished rows, locked until the calling transaction ends. SKIP LOCKED means a
     * second relay (another instance, or an overlapping run) skips rows already being published
     * instead of waiting for them or publishing them twice. Must be called inside a transaction.
     */
    @Query(value = """
            SELECT * FROM outbox
            WHERE published_at IS NULL
            ORDER BY id
            LIMIT :limit
            FOR UPDATE SKIP LOCKED""", nativeQuery = true)
    List<OutboxEvent> findUnpublishedBatch(@Param("limit") int limit);
}
