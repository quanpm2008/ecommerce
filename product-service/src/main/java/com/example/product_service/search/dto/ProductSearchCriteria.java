package com.example.product_service.search.dto;

import java.util.UUID;

/**
 * Filter criteria for public product catalog search.
 */
public record ProductSearchCriteria(
        String query,
        UUID categoryId,
        UUID sellerId,
        Long minPriceVnd,
        Long maxPriceVnd,
        Long minSoldCount,
        Double minRating
) {
    public ProductSearchCriteria(
            String query,
            UUID categoryId,
            UUID sellerId,
            Long minPriceVnd,
            Long maxPriceVnd) {
        this(query, categoryId, sellerId, minPriceVnd, maxPriceVnd, null, null);
    }
}
