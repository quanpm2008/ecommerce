package com.example.product_service.ai.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

/**
 * Request payload for {@code POST /api/v1/products/ai-search}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiSearchRequest {

    @Size(max = 100, message = "Từ khóa tìm kiếm tối đa 100 ký tự")
    private String query;

    private UUID categoryId;

    private UUID sellerId;

    @Min(value = 0, message = "minPriceVnd không được âm")
    private Long minPriceVnd;

    @Min(value = 0, message = "maxPriceVnd không được âm")
    private Long maxPriceVnd;

    @Min(value = 1, message = "page phải >= 1")
    @Builder.Default
    private Integer page = 1;

    @Min(value = 1, message = "size phải >= 1")
    @Max(value = 100, message = "size tối đa là 100")
    @Builder.Default
    private Integer size = 20;
}
