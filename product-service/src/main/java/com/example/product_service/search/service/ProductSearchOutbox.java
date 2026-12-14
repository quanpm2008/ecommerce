package com.example.product_service.search.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Records product search sync intents into {@code product_search_outbox} inside the caller's DB transaction.
 */
@Service
@RequiredArgsConstructor
public class ProductSearchOutbox {

    private final JdbcClient jdbc;

    public void enqueue(UUID productId, String eventType) {
        if (productId == null || eventType == null || eventType.isBlank()) {
            return;
        }
        jdbc.sql("""
                insert into product_search_outbox (product_id, event_type)
                values (:productId, :eventType)
                """)
                .param("productId", productId)
                .param("eventType", eventType)
                .update();
    }

    public void enqueueCategoryProducts(UUID categoryId, String eventType) {
        if (categoryId == null || eventType == null || eventType.isBlank()) {
            return;
        }
        jdbc.sql("""
                insert into product_search_outbox (product_id, event_type)
                select p.product_id, :eventType
                from products p
                where p.category_id = :categoryId
                """)
                .param("categoryId", categoryId)
                .param("eventType", eventType)
                .update();
    }
}
