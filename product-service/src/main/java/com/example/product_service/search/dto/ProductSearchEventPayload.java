package com.example.product_service.search.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Outbox and Kafka event payload carrying product identity and monotonic outbox version.
 */
public record ProductSearchEventPayload(
        Long eventId,
        UUID productId,
        String eventType,
        Long version,
        Instant occurredAt
) {
}
