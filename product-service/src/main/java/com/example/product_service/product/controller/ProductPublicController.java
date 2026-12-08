package com.example.product_service.product.controller;

import com.example.product_service.ai.dto.AiSearchRequest;
import com.example.product_service.ai.dto.AiSearchResponse;
import com.example.product_service.ai.service.ProductAiSearchService;
import com.example.product_service.ai.service.ProductRecommendationService;
import com.example.product_service.common.response.ApiPageResponse;
import com.example.product_service.common.response.ApiResponse;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.dto.response.ProductDetailResponse;
import com.example.product_service.product.service.ProductService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@Tag(name = "2. Products - Public", description = "Tìm kiếm và xem chi tiết sản phẩm công khai")
@RestController
@RequestMapping({"/products", "/api/v1/products"})
@RequiredArgsConstructor
public class ProductPublicController {

    private final ProductService productService;
    private final ProductAiSearchService productAiSearchService;
    private final ProductRecommendationService productRecommendationService;

    @Operation(summary = "Tìm kiếm và lọc sản phẩm công khai (hỗ trợ search, filter danh mục/giá/seller, pagination)")
    @GetMapping
    public ResponseEntity<ApiPageResponse<ProductCardResponse>> searchProducts(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID categoryId,
            @RequestParam(required = false) UUID sellerId,
            @RequestParam(required = false) Long minPriceVnd,
            @RequestParam(required = false) Long maxPriceVnd,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt,desc") String sort) {

        int zeroBasedPage = Math.max(page - 1, 0);

        String[] parts = sort.split(",");
        Sort s = Sort.by(parts.length > 1 && parts[1].equalsIgnoreCase("asc") ? Sort.Direction.ASC : Sort.Direction.DESC, parts[0]);
        Pageable pageable = PageRequest.of(zeroBasedPage, size, s);

        return ResponseEntity.ok(productService.searchPublicProducts(q, categoryId, sellerId, minPriceVnd, maxPriceVnd, pageable));
    }

    @Operation(summary = "Tìm kiếm thông minh bằng AI (Query-to-Filter + Hybrid RRF, tự động fallback khi AI lỗi)")
    @PostMapping("/ai-search")
    public ResponseEntity<ApiResponse<AiSearchResponse>> aiSearch(@Valid @RequestBody AiSearchRequest request) {
        return ResponseEntity.ok(ApiResponse.of(productAiSearchService.aiSearch(request)));
    }

    @Operation(summary = "Xem chi tiết sản phẩm công khai (kèm thông tin Seller, tồn kho khả dụng)")
    @GetMapping("/{productId}")
    public ResponseEntity<ApiResponse<ProductDetailResponse>> getProductDetail(@PathVariable UUID productId) {
        return ResponseEntity.ok(ApiResponse.of(productService.getProductDetail(productId)));
    }

    @Operation(summary = "Gợi ý các sản phẩm liên quan (ưu tiên tương đồng ngữ nghĩa AI và còn hàng, fallback cùng danh mục)")
    @GetMapping("/{productId}/related")
    public ResponseEntity<ApiResponse<List<ProductCardResponse>>> getRelatedProducts(
            @PathVariable UUID productId,
            @RequestParam(defaultValue = "8") Integer limit) {
        return ResponseEntity.ok(ApiResponse.of(productRecommendationService.getRelatedProducts(productId, limit)));
    }

    @Operation(summary = "Gợi ý sản phẩm thay thế đang còn hàng khi sản phẩm đang xem hết hàng")
    @GetMapping("/{productId}/alternatives")
    public ResponseEntity<ApiResponse<List<ProductCardResponse>>> getAlternativeProducts(
            @PathVariable UUID productId,
            @RequestParam(defaultValue = "6") Integer limit) {
        return ResponseEntity.ok(ApiResponse.of(productRecommendationService.getAlternativeProducts(productId, limit)));
    }
}
