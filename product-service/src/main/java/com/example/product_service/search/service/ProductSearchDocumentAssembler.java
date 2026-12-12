package com.example.product_service.search.service;

import com.example.product_service.category.entity.Category;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.common.RequestContextAsync;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.validator.ProductValidator;
import com.example.product_service.review.dto.ReviewSummaryDto;
import com.example.product_service.review.service.ReviewService;
import com.example.product_service.search.dto.ProductSearchDocument;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Builds {@link ProductSearchDocument} projections in batch without holding DB transactions across HTTP calls.
 */
@Service
@RequiredArgsConstructor
public class ProductSearchDocumentAssembler {

    private static final String DEFAULT_CATEGORY_NAME = "Danh mục";
    private static final String DEFAULT_SELLER_NAME = "Gian hàng";

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final ReviewService reviewService;
    private final IdentityClientAdapter identityClientAdapter;
    private final ProductValidator productValidator;

    public Optional<ProductSearchDocument> assemble(UUID productId) {
        return productRepository.findById(productId)
                .map(product -> assembleBatch(List.of(product)).getFirst());
    }

    public List<ProductSearchDocument> assembleBatch(List<Product> products) {
        if (products == null || products.isEmpty()) {
            return List.of();
        }
        List<UUID> productIds = products.stream().map(Product::getProductId).toList();
        List<UUID> categoryIds = products.stream().map(Product::getCategoryId).filter(Objects::nonNull).distinct().toList();
        List<UUID> sellerIds = products.stream().map(Product::getSellerId).filter(Objects::nonNull).distinct().toList();

        CompletableFuture<Map<UUID, Boolean>> sellableFuture = RequestContextAsync.supplyAsync(
                () -> identityClientAdapter.requireSellableMap(sellerIds));
        CompletableFuture<Map<UUID, String>> sellerNamesFuture = RequestContextAsync.supplyAsync(
                () -> identityClientAdapter.getSellerNames(sellerIds));

        Map<UUID, String> categoryNames = categoryIds.isEmpty()
                ? Map.of()
                : categoryRepository.findAllById(categoryIds).stream()
                        .collect(Collectors.toMap(Category::getCategoryId, Category::getCategoryName));
        Map<UUID, ReviewSummaryDto> reviews = reviewService.getProductReviewSummaries(productIds);

        Map<UUID, Boolean> sellableMap = sellableFuture.join();
        Map<UUID, String> sellerNames = sellerNamesFuture.join();

        return products.stream()
                .map(p -> toDocument(
                        p,
                        categoryNames.getOrDefault(p.getCategoryId(), DEFAULT_CATEGORY_NAME),
                        Boolean.TRUE.equals(sellableMap.get(p.getSellerId())),
                        sellerNames.getOrDefault(p.getSellerId(), DEFAULT_SELLER_NAME),
                        reviews.get(p.getProductId())))
                .toList();
    }

    private ProductSearchDocument toDocument(
            Product product,
            String categoryName,
            boolean sellerSellable,
            String sellerName,
            ReviewSummaryDto summary) {
        Instant createdAt = product.getCreatedAt() != null ? product.getCreatedAt().toInstant() : Instant.now();
        Instant updatedAt = product.getUpdatedAt() != null ? product.getUpdatedAt().toInstant() : createdAt;
        double ratingAverage = summary != null && summary.getRatingAverage() != null ? summary.getRatingAverage() : 0.0;
        long ratingCount = summary != null && summary.getRatingCount() != null ? summary.getRatingCount() : 0L;
        return new ProductSearchDocument(
                product.getProductId(),
                product.getProductName(),
                product.getDescription(),
                product.getCategoryId(),
                categoryName,
                product.getSellerId(),
                sellerName,
                product.getPriceVnd(),
                product.getStatus().name(),
                sellerSellable,
                productValidator.resolveCoverImageUrl(product.getMedia()),
                ratingAverage,
                ratingCount,
                createdAt,
                updatedAt
        );
    }
}
