package com.example.product_service.ai.service;

import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.repository.specification.ProductSpecification;
import com.example.product_service.product.service.ProductService;
import com.example.product_service.product.service.PublicProductSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provides semantic related products and in-stock out-of-stock alternatives using stored pgvector embeddings,
 * falling back to category-based recommendations when AI is disabled or embeddings are not yet ready.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductRecommendationService {

    private static final int DEFAULT_RELATED_LIMIT = 8;
    private static final int DEFAULT_ALTERNATIVE_LIMIT = 6;
    private static final int MAX_LIMIT = 20;
    private static final String IN_STOCK = "IN_STOCK";

    private final ProductService productService;
    private final ProductRepository productRepository;
    private final ProductVectorJdbcRepository vectorJdbcRepository;
    private final PublicProductSupport publicProductSupport;
    private final AiProperties aiProperties;

    /**
     * Returns related SELLING products ordered by semantic vector similarity (with IN_STOCK prioritized),
     * falling back to same-category products if no READY embedding is available.
     */
    public List<ProductCardResponse> getRelatedProducts(UUID productId, Integer limit) {
        publicProductSupport.requireSellablePublicProduct(productId);
        int fetchLimit = clampLimit(limit, DEFAULT_RELATED_LIMIT);

        if (aiProperties.isEnabled()) {
            try {
                List<UUID> allowedSellers = publicProductSupport.resolveAllowedSellers(null);
                if (allowedSellers.isEmpty()) {
                    return Collections.emptyList();
                }
                int candidateLimit = Math.max(fetchLimit * 3, 20);
                List<UUID> neighborIds = vectorJdbcRepository.findNearestNeighborsForProduct(
                        productId, allowedSellers, null, null, null, null, candidateLimit);
                if (!neighborIds.isEmpty()) {
                    List<ProductCardResponse> cards = publicProductSupport.loadOrderedProductCards(neighborIds);
                    return cards.stream()
                            .sorted(Comparator.comparingInt(c -> IN_STOCK.equals(c.getStockStatus()) ? 0 : 1))
                            .limit(fetchLimit)
                            .toList();
                }
            } catch (RuntimeException ex) {
                log.warn("Vector related lookup failed for product {}, falling back to category: {}", productId, ex.getMessage());
            }
        }

        return productService.getRelatedProducts(productId, fetchLimit);
    }

    /**
     * Returns strictly IN_STOCK alternative SELLING products (UC-B01.ALT-02), prioritizing +/-30% price band
     * and semantic similarity, falling back to same-category IN_STOCK products when embeddings are unavailable.
     */
    public List<ProductCardResponse> getAlternativeProducts(UUID productId, Integer limit) {
        Product source = publicProductSupport.requireSellablePublicProduct(productId);
        int fetchLimit = clampLimit(limit, DEFAULT_ALTERNATIVE_LIMIT);

        List<UUID> allowedSellers = publicProductSupport.resolveAllowedSellers(null);
        if (allowedSellers.isEmpty()) {
            return Collections.emptyList();
        }

        long minBand = Math.round(source.getPriceVnd() * 0.7d);
        long maxBand = Math.round(source.getPriceVnd() * 1.3d);
        Map<UUID, ProductCardResponse> collected = new LinkedHashMap<>();

        if (aiProperties.isEnabled()) {
            try {
                int bandCandidates = Math.max(fetchLimit * 5, 30);
                List<UUID> nearIds = vectorJdbcRepository.findNearestNeighborsForProduct(
                        productId, allowedSellers, null, minBand, maxBand, null, bandCandidates);
                appendCards(collected, publicProductSupport.loadOrderedInStockProductCards(
                        nearIds, excludedIds(productId, collected), fetchLimit));

                if (collected.size() < fetchLimit) {
                    int wideCandidates = Math.max(fetchLimit * 6, 40);
                    List<UUID> wideIds = vectorJdbcRepository.findNearestNeighborsForProduct(
                            productId, allowedSellers, null, null, null, null, wideCandidates);
                    appendCards(collected, publicProductSupport.loadOrderedInStockProductCards(
                            wideIds, excludedIds(productId, collected), fetchLimit - collected.size()));
                }
            } catch (RuntimeException ex) {
                log.warn("Vector alternatives lookup failed for product {}, falling back to category: {}", productId, ex.getMessage());
                collected.clear();
            }
        }

        if (collected.size() < fetchLimit) {
            collectCategoryInStockAlternatives(collected, source, allowedSellers, minBand, maxBand, fetchLimit);
        }

        return List.copyOf(collected.values());
    }

    private void collectCategoryInStockAlternatives(
            Map<UUID, ProductCardResponse> collected,
            Product source,
            List<UUID> allowedSellers,
            long minBand,
            long maxBand,
            int fetchLimit) {
        int candidateSize = Math.max(fetchLimit * 5, 30);
        PageRequest pageable = PageRequest.of(0, candidateSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        Specification<Product> bandSpec = ProductSpecification.filterPublic(
                null, source.getCategoryId(), null, minBand, maxBand, allowedSellers);
        List<Product> bandProducts = productRepository.findAll(bandSpec, pageable).getContent();
        appendCards(collected, publicProductSupport.toInStockProductCardResponses(
                bandProducts, excludedIds(source.getProductId(), collected), fetchLimit - collected.size()));

        if (collected.size() < fetchLimit) {
            Specification<Product> wideSpec = ProductSpecification.filterPublic(
                    null, source.getCategoryId(), null, null, null, allowedSellers);
            List<Product> wideProducts = productRepository.findAll(wideSpec, pageable).getContent();
            appendCards(collected, publicProductSupport.toInStockProductCardResponses(
                    wideProducts, excludedIds(source.getProductId(), collected), fetchLimit - collected.size()));
        }
    }

    private static Set<UUID> excludedIds(UUID sourceProductId, Map<UUID, ProductCardResponse> collected) {
        Set<UUID> excluded = new HashSet<>(collected.keySet());
        excluded.add(sourceProductId);
        return excluded;
    }

    private void appendCards(Map<UUID, ProductCardResponse> collected, List<ProductCardResponse> cards) {
        for (ProductCardResponse card : cards) {
            collected.putIfAbsent(card.getProductId(), card);
        }
    }

    private int clampLimit(Integer limit, int defaultValue) {
        return (limit != null && limit > 0) ? Math.min(limit, MAX_LIMIT) : defaultValue;
    }
}
