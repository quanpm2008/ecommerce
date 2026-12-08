package com.example.product_service.ai.dto;

import java.util.UUID;

/**
 * Structured search intent extracted from a natural language Vietnamese query.
 */
public record ParsedSearchIntent(
        String semanticQuery,
        UUID categoryId,
        Long minPriceVnd,
        Long maxPriceVnd
) {
}
