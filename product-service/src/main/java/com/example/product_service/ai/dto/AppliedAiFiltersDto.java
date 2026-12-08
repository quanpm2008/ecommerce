package com.example.product_service.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * Effective filters applied during AI search after merging explicit request bounds and AI-parsed intent.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AppliedAiFiltersDto {
    private String semanticQuery;
    private UUID categoryId;
    private Long minPriceVnd;
    private Long maxPriceVnd;
    private boolean intentParsedByAi;
}
