package com.example.product_service.search.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Denormalized product projection stored in OpenSearch for catalog search and recommendations.
 */
public record ProductSearchDocument(
        UUID productId,
        String productName,
        String description,
        UUID categoryId,
        String categoryName,
        UUID sellerId,
        String sellerName,
        Long priceVnd,
        String status,
        boolean sellerSellable,
        String coverMediaKey,
        Double ratingAverage,
        Long ratingCount,
        Instant createdAt,
        Instant updatedAt
) {
}
