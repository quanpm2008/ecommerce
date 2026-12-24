package com.example.product_service.product.service;

import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.identity.SellerDisplayCache;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.common.RequestContextAsync;
import com.example.product_service.media.service.S3MediaStorage;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Shared helper for enforcing G-06 sellable-seller filtering and building public {@link ProductCardResponse} items.
 */
@Component
@RequiredArgsConstructor
public class PublicProductSupport {

    private static final String DEFAULT_SELLER_NAME = "Gian hàng";

    private final ProductRepository productRepository;
    private final ReviewService reviewService;
    private final IdentityClientAdapter identityClientAdapter;
    private final SellerDisplayCache sellerDisplayCache;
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
        return toProductCardResponses(loadOrderedProducts(orderedIds));
    }

    public java.util.Set<UUID> filterLiveSellableSellers(List<UUID> sellerIds) {
        if (sellerIds == null || sellerIds.isEmpty()) {
            return Collections.emptySet();
        }
        Map<UUID, Boolean> sellable = identityClientAdapter.getSellableMap(sellerIds);
        return sellerIds.stream()
                .filter(id -> Boolean.TRUE.equals(sellable.get(id)))
                .collect(java.util.stream.Collectors.toSet());
    }

    public Map<UUID, String> getPublicCardSellerNames(List<UUID> sellerIds) {
        return sellerDisplayCache.getPublicCardSellerNames(sellerIds);
    }

    public Map<UUID, Long> getCachedSoldCountMap() {
        return orderInventoryClientAdapter.getCachedSoldCountMap();
    }

    /**
     * Fetches candidate products in ranking order, keeps only up to {@code limit} IN_STOCK items (excluding
     * {@code excludedProductIds}), and enriches only those selected items.
     */
    public List<ProductCardResponse> loadOrderedInStockProductCards(
            List<UUID> orderedIds, Set<UUID> excludedProductIds, int limit) {
        return toInStockProductCardResponses(loadOrderedProducts(orderedIds), excludedProductIds, limit);
    }

    /**
     * Filters {@code candidates} to IN_STOCK items first using a single availability batch, then enriches at most
     * {@code limit} selected products with batch review summaries and seller names.
     */
    public List<ProductCardResponse> toInStockProductCardResponses(
            List<Product> candidates, Set<UUID> excludedProductIds, int limit) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        Set<UUID> excluded = excludedProductIds != null ? excludedProductIds : Collections.emptySet();
        List<Product> eligible = candidates.stream()
                .filter(p -> p.getProductId() != null && !excluded.contains(p.getProductId()))
                .toList();
        if (eligible.isEmpty()) {
            return Collections.emptyList();
        }

        List<UUID> eligibleIds = eligible.stream().map(Product::getProductId).toList();
        Map<UUID, Integer> availabilityMap = orderInventoryClientAdapter.getCachedAvailabilityMap(eligibleIds);
        List<Product> selected = eligible.stream()
                .filter(p -> availabilityMap.getOrDefault(p.getProductId(), 0) > 0)
                .limit(limit)
                .toList();
        if (selected.isEmpty()) {
            return Collections.emptyList();
        }
        return enrichWithKnownAvailability(selected, availabilityMap);
    }

    /**
     * Enriches public products with live availability, review summary, and seller display name in parallel batches.
     */
    public List<ProductCardResponse> toProductCardResponses(List<Product> products) {
        if (products == null || products.isEmpty()) {
            return Collections.emptyList();
        }
        List<UUID> productIds = products.stream().map(Product::getProductId).toList();
        List<UUID> sellerIds = products.stream().map(Product::getSellerId).filter(Objects::nonNull).distinct().toList();

        CompletableFuture<Map<UUID, Integer>> availabilityFuture = RequestContextAsync.supplyAsync(
                () -> orderInventoryClientAdapter.getCachedAvailabilityMap(productIds));
        CompletableFuture<Map<UUID, String>> sellerNamesFuture = RequestContextAsync.supplyAsync(
                () -> sellerDisplayCache.getPublicCardSellerNames(sellerIds));
        CompletableFuture<Map<UUID, Long>> soldCountsFuture = RequestContextAsync.supplyAsync(
                orderInventoryClientAdapter::getCachedSoldCountMap);
        Map<UUID, ReviewSummaryDto> reviewSummaries = reviewService.getProductReviewSummaries(productIds);

        Map<UUID, Integer> availabilityMap = availabilityFuture.join();
        Map<UUID, String> sellerNames = sellerNamesFuture.join();
        Map<UUID, Long> soldCounts = soldCountsFuture.join();
        return mapProductCards(products, availabilityMap, reviewSummaries, sellerNames, soldCounts);
    }

    private List<Product> loadOrderedProducts(List<UUID> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty()) {
            return Collections.emptyList();
        }
        Map<UUID, Product> byId = new HashMap<>();
        for (Product product : productRepository.findByProductIdIn(orderedIds)) {
            byId.put(product.getProductId(), product);
        }
        return orderedIds.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .toList();
    }

    private List<ProductCardResponse> enrichWithKnownAvailability(
            List<Product> selected, Map<UUID, Integer> availabilityMap) {
        List<UUID> selectedIds = selected.stream().map(Product::getProductId).toList();
        List<UUID> sellerIds = selected.stream().map(Product::getSellerId).filter(Objects::nonNull).distinct().toList();

        CompletableFuture<Map<UUID, String>> sellerNamesFuture = RequestContextAsync.supplyAsync(
                () -> sellerDisplayCache.getPublicCardSellerNames(sellerIds));
        CompletableFuture<Map<UUID, Long>> soldCountsFuture = RequestContextAsync.supplyAsync(
                orderInventoryClientAdapter::getCachedSoldCountMap);
        Map<UUID, ReviewSummaryDto> reviewSummaries = reviewService.getProductReviewSummaries(selectedIds);
        Map<UUID, String> sellerNames = sellerNamesFuture.join();
        Map<UUID, Long> soldCounts = soldCountsFuture.join();
        return mapProductCards(selected, availabilityMap, reviewSummaries, sellerNames, soldCounts);
    }

    private List<ProductCardResponse> mapProductCards(
            List<Product> products,
            Map<UUID, Integer> availabilityMap,
            Map<UUID, ReviewSummaryDto> reviewSummaries,
            Map<UUID, String> sellerNames,
            Map<UUID, Long> soldCounts) {
        return products.stream()
                .map(p -> {
                    int availableQty = availabilityMap.getOrDefault(p.getProductId(), 0);
                    ReviewSummaryDto summary = reviewSummaries.get(p.getProductId());
                    double ratingAverage = summary != null && summary.getRatingAverage() != null
                            ? summary.getRatingAverage() : 0.0;
                    long ratingCount = summary != null && summary.getRatingCount() != null
                            ? summary.getRatingCount() : 0L;
                    long soldCount = soldCounts.getOrDefault(p.getProductId(), 0L);
                    String sellerName = p.getSellerId() != null
                            ? sellerNames.getOrDefault(p.getSellerId(), DEFAULT_SELLER_NAME)
                            : DEFAULT_SELLER_NAME;
                    return ProductCardResponse.builder()
                            .productId(p.getProductId())
                            .productName(p.getProductName())
                            .priceVnd(p.getPriceVnd())
                            .coverImageUrl(s3MediaStorage.resolveReadUrl(
                                    productValidator.resolveCoverImageUrl(p.getMedia())))
                            .ratingAverage(ratingAverage)
                            .ratingCount(ratingCount)
                            .soldCount(soldCount)
                            .stockStatus(availableQty > 0 ? "IN_STOCK" : "OUT_OF_STOCK")
                            .sellerId(p.getSellerId())
                            .sellerName(sellerName)
                            .build();
                })
                .toList();
    }
}
