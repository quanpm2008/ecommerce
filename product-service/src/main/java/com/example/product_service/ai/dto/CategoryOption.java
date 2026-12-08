package com.example.product_service.ai.dto;

import java.util.UUID;

/**
 * Visible category choice passed to query intent parsing.
 */
public record CategoryOption(UUID categoryId, String categoryName) {
}
