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
        Long maxPriceVnd
) {
}
