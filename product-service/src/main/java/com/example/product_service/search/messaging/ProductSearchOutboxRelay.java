package com.example.product_service.search.messaging;

import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchEventPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Polls {@code product_search_outbox} using lease locking and publishes due product events to Kafka.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "product.search.kafka.enabled", havingValue = "true")
public class ProductSearchOutboxRelay {

    private final JdbcClient jdbc;
    private final ProductSearchKafkaPublisher publisher;
    private final ProductOpenSearchProperties properties;

    @Scheduled(fixedDelayString = "${product.search.outbox.poll-ms:1000}")
    public void scheduledRelay() {
        relayOnce();
    }

    public int relayOnce() {
        UUID leaseId = UUID.randomUUID();
        int batchSize = Math.max(1, properties.getOutbox().getBatchSize());
        List<OutboxRow> claimed = jdbc.sql("""
                with due as (
                    select outbox_id
                    from product_search_outbox
                    where published_at is null
                      and next_attempt_at <= statement_timestamp()
                      and (lease_until is null or lease_until <= statement_timestamp())
                    order by outbox_id
                    limit :batchSize
                    for update skip locked
                )
                update product_search_outbox o
                set lease_id = :leaseId,
                    lease_until = statement_timestamp() + interval '30 seconds'
                from due
                where o.outbox_id = due.outbox_id
                returning o.outbox_id, o.product_id, o.event_type, o.created_at
                """)
                .param("batchSize", batchSize)
                .param("leaseId", leaseId)
                .query((rs, rowNum) -> new OutboxRow(
                        rs.getLong("outbox_id"),
                        rs.getObject("product_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getTimestamp("created_at").toInstant()))
                .list();

        int published = 0;
        for (OutboxRow row : claimed) {
            try {
                publisher.publish(new ProductSearchEventPayload(
                        row.outboxId(),
                        row.productId(),
                        row.eventType(),
                        row.outboxId(),
                        row.createdAt()));
                jdbc.sql("""
                        update product_search_outbox
                        set published_at = statement_timestamp(),
                            lease_id = null,
                            lease_until = null,
                            last_error = null
                        where outbox_id = :outboxId and lease_id = :leaseId
                        """)
                        .param("outboxId", row.outboxId())
                        .param("leaseId", leaseId)
                        .update();
                published++;
            } catch (RuntimeException failure) {
                String msg = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
                jdbc.sql("""
                        update product_search_outbox
                        set attempts = attempts + 1,
                            next_attempt_at = statement_timestamp() + interval '5 seconds',
                            lease_id = null,
                            lease_until = null,
                            last_error = :error
                        where outbox_id = :outboxId and lease_id = :leaseId
                        """)
                        .param("error", msg.length() > 500 ? msg.substring(0, 500) : msg)
                        .param("outboxId", row.outboxId())
                        .param("leaseId", leaseId)
                        .update();
                log.warn("Failed relaying product search outbox {} for product {}: {}",
                        row.outboxId(), row.productId(), msg);
            }
        }
        return published;
    }

    private record OutboxRow(Long outboxId, UUID productId, String eventType, Instant createdAt) {
    }
}
