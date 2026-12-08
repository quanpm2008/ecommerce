package com.example.product_service.product.service;

import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.media.service.S3MediaStorage;
import com.example.product_service.product.dto.SellerPublicDto;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.validator.ProductValidator;
import com.example.product_service.review.dto.ReviewSummaryDto;
import com.example.product_service.review.service.ReviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Shared helper for enforcing G-06 sellable-seller filtering and building public {@link ProductCardResponse} items.
 */
@Component
@RequiredArgsConstructor
public class PublicProductSupport {

    private final ProductRepository productRepository;
    private final ReviewService reviewService;
    private final IdentityClientAdapter identityClientAdapter;
    private final OrderInventoryClientAdapter orderInventoryClientAdapter;
    private final ProductValidator productValidator;
    private final S3MediaStorage s3MediaStorage;

    /**
     * Loads a public product that is actively SELLING and belongs to a G-06 sellable seller.
     */
    public Product requireSellablePublicProduct(UUID productId) {
        Product p = productRepository.findById(productId)
                .orElseThrow(() -> new ProductNotFoundException("Không tìm thấy sản phẩm với mã: " + productId));
        if (p.getStatus() != ProductStatus.SELLING || !identityClientAdapter.isSellerSellable(p.getSellerId())) {
            throw new ProductNotFoundException("Sản phẩm không còn bán hoặc không tồn tại: " + productId);
        }
        return p;
    }

    /**
     * Resolves seller IDs permitted under G-06 (Seller APPROVED/ACTIVE, User ACTIVE, SELLER role active).
     */
    public List<UUID> resolveAllowedSellers(UUID sellerId) {
        if (sellerId != null) {
            return identityClientAdapter.isSellerSellable(sellerId)
                    ? List.of(sellerId)
                    : Collections.emptyList();
        }
        List<UUID> candidateSellers = productRepository.findDistinctSellerIdsByStatus(ProductStatus.SELLING);
        if (candidateSellers.isEmpty()) {
            return Collections.emptyList();
        }
        Map<UUID, Boolean> sellableMap = identityClientAdapter.getSellableMap(candidateSellers);
        return candidateSellers.stream()
                .filter(id -> Boolean.TRUE.equals(sellableMap.get(id)))
                .toList();
    }

    /**
     * Fetches products by ID while preserving caller ranking order and enriches them into {@link ProductCardResponse}.
     */
    public List<ProductCardResponse> loadOrderedProductCards(List<UUID> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty()) {
            return Collections.emptyList();
        }
        Map<UUID, Product> byId = new HashMap<>();
        for (Product product : productRepository.findByProductIdIn(orderedIds)) {
            byId.put(product.getProductId(), product);
        }
        List<Product> orderedProducts = orderedIds.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .toList();
        return toProductCardResponses(orderedProducts);
    }

    /**
     * Enriches public products with live availability, review summary, and seller display name.
     */
    public List<ProductCardResponse> toProductCardResponses(List<Product> products) {
        if (products == null || products.isEmpty()) {
            return Collections.emptyList();
        }
        Map<UUID, Integer> availabilityMap = orderInventoryClientAdapter.getAvailabilityMap(
                products.stream().map(Product::getProductId).toList());
        return products.stream()
                .map(p -> toProductCardResponse(p, availabilityMap.getOrDefault(p.getProductId(), 0)))
                .toList();
    }

    public ProductCardResponse toProductCardResponse(Product p, int availableQty) {
        ReviewSummaryDto summary = reviewService.getProductReviewSummary(p.getProductId());
        SellerPublicDto seller = identityClientAdapter.getSellerPublic(p.getSellerId());

        return ProductCardResponse.builder()
                .productId(p.getProductId())
                .productName(p.getProductName())
                .priceVnd(p.getPriceVnd())
                .coverImageUrl(s3MediaStorage.resolveReadUrl(productValidator.resolveCoverImageUrl(p.getMedia())))
                .ratingAverage(summary.getRatingAverage())
                .ratingCount(summary.getRatingCount())
                .stockStatus(availableQty > 0 ? "IN_STOCK" : "OUT_OF_STOCK")
                .sellerId(p.getSellerId())
                .sellerName(seller != null ? seller.getSellerName() : "Gian hàng")
                .build();
    }
}
