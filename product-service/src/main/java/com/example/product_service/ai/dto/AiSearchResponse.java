package com.example.product_service.ai.dto;

import com.example.product_service.common.response.PageMetaResponse;
import com.example.product_service.product.dto.response.ProductCardResponse;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Response payload for {@code POST /api/v1/products/ai-search}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiSearchResponse {
    private List<ProductCardResponse> items;
    private PageMetaResponse meta;
    private AppliedAiFiltersDto appliedFilters;
    private boolean fallbackUsed;
}
