package com.example.product_service.ai.service;

import java.util.UUID;

/**
 * Internal Spring application event emitted after a product is created or updated.
 */
public record ProductChangedEvent(UUID productId) {
}
