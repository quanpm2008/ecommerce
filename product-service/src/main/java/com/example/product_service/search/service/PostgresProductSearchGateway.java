package com.example.product_service.search.service;

import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.repository.specification.ProductSpecification;
import com.example.product_service.product.service.PublicProductSupport;
import com.example.product_service.search.dto.ProductSearchCriteria;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL fallback implementation of {@link ProductSearchGateway} enforcing P-37 and live G-06 filtering.
 */
@Component
@RequiredArgsConstructor
public class PostgresProductSearchGateway implements ProductSearchGateway {

    private static final int DEFAULT_RELATED_LIMIT = 8;
    private static final int DEFAULT_ALTERNATIVE_LIMIT = 6;
    private static final int MAX_RECOMMEND_LIMIT = 20;
    private static final String IN_STOCK = "IN_STOCK";

    private final ProductRepository productRepository;
    private final PublicProductSupport publicProductSupport;
    private final IdentityClientAdapter identityClientAdapter;

    @Override
    public Page<ProductCardResponse> searchPublicProducts(ProductSearchCriteria criteria, Pageable pageable) {
        List<UUID> allowedSellers = publicProductSupport.resolveAllowedSellers(criteria.sellerId());
        if (allowedSellers.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, 0L);
        }

        Specification<Product> spec = ProductSpecification.filterPublic(
                criteria.query(),
                criteria.categoryId(),
                criteria.sellerId(),
                criteria.minPriceVnd(),
                criteria.maxPriceVnd(),
                allowedSellers);
        var soldSort = pageable.getSort().getOrderFor("soldCount");
        var ratingSort = pageable.getSort().getOrderFor("ratingAverage");
        boolean hasMinSold = criteria.minSoldCount() != null && criteria.minSoldCount() > 0;
        boolean hasMinRating = criteria.minRating() != null && criteria.minRating() > 0;

        if (soldSort != null || hasMinSold || hasMinRating) {
            List<Product> allMatching = productRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt"));
            Map<UUID, Long> soldCounts = publicProductSupport.getCachedSoldCountMap();
            if (hasMinSold) {
                long threshold = criteria.minSoldCount();
                allMatching = allMatching.stream()
                        .filter(p -> soldCounts.getOrDefault(p.getProductId(), 0L) >= threshold)
                        .toList();
            }

            List<ProductCardResponse> cards = publicProductSupport.toProductCardResponses(allMatching);
            if (hasMinRating) {
                double minRating = criteria.minRating();
                cards = cards.stream()
                        .filter(c -> c.getRatingCount() != null && c.getRatingCount() > 0
                                && c.getRatingAverage() != null && c.getRatingAverage() >= minRating)
                        .toList();
            }

            Comparator<ProductCardResponse> comparator = null;
            if (soldSort != null) {
                comparator = Comparator.comparingLong(c -> c.getSoldCount() != null ? c.getSoldCount() : 0L);
                if (soldSort.isDescending()) {
                    comparator = comparator.reversed();
                }
            } else if (ratingSort != null) {
                comparator = Comparator.comparing(
                        ProductCardResponse::getRatingAverage,
                        Comparator.nullsLast(Comparator.naturalOrder()));
                if (ratingSort.isDescending()) {
                    comparator = comparator.reversed();
                }
            } else {
                var priceSort = pageable.getSort().getOrderFor("priceVnd");
                if (priceSort != null) {
                    comparator = Comparator.comparingLong(c -> c.getPriceVnd() != null ? c.getPriceVnd() : 0L);
                    if (priceSort.isDescending()) {
                        comparator = comparator.reversed();
                    }
                }
            }
            if (comparator != null) {
                cards = cards.stream().sorted(comparator).toList();
            }

            int from = (int) pageable.getOffset();
            int to = Math.min(from + pageable.getPageSize(), cards.size());
            List<ProductCardResponse> slice = from >= cards.size() ? Collections.emptyList() : cards.subList(from, to);
            return new PageImpl<>(slice, pageable, cards.size());
        }

        Pageable queryPageable = ratingSort != null
                ? PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), Sort.by(Sort.Direction.DESC, "createdAt"))
                : pageable;
        Page<Product> page = productRepository.findAll(spec, queryPageable);

        List<ProductCardResponse> cards = publicProductSupport.toProductCardResponses(page.getContent());
        if (ratingSort != null) {
            Comparator<ProductCardResponse> comparator = Comparator.comparing(
                    ProductCardResponse::getRatingAverage,
                    Comparator.nullsLast(Comparator.naturalOrder()));
            if (ratingSort.isDescending()) {
                comparator = comparator.reversed();
            }
            cards = cards.stream().sorted(comparator).toList();
        }
        return new PageImpl<>(cards, pageable, page.getTotalElements());
    }

    @Override
    public List<ProductCardResponse> getRelatedProducts(UUID productId, Integer limit) {
        Product source = publicProductSupport.requireSellablePublicProduct(productId);
        int fetchLimit = clampLimit(limit, DEFAULT_RELATED_LIMIT);

        List<Product> candidates = productRepository.findByCategoryIdAndStatusAndProductIdNot(
                source.getCategoryId(), ProductStatus.SELLING, productId, PageRequest.of(0, fetchLimit * 2));
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }

        Map<UUID, Boolean> sellableMap = identityClientAdapter.getSellableMap(
                candidates.stream().map(Product::getSellerId).distinct().toList());
        List<Product> sellable = candidates.stream()
                .filter(p -> Boolean.TRUE.equals(sellableMap.get(p.getSellerId())))
                .limit(fetchLimit)
                .toList();

        return publicProductSupport.toProductCardResponses(sellable).stream()
                .sorted(Comparator.comparingInt(c -> IN_STOCK.equals(c.getStockStatus()) ? 0 : 1))
                .toList();
    }

    @Override
    public List<ProductCardResponse> getAlternativeProducts(UUID productId, Integer limit) {
        Product source = publicProductSupport.requireSellablePublicProduct(productId);
        int fetchLimit = clampLimit(limit, DEFAULT_ALTERNATIVE_LIMIT);

        List<UUID> allowedSellers = publicProductSupport.resolveAllowedSellers(null);
        if (allowedSellers.isEmpty()) {
            return Collections.emptyList();
        }

        long minBand = Math.round(source.getPriceVnd() * 0.7d);
        long maxBand = Math.round(source.getPriceVnd() * 1.3d);
        int candidateSize = Math.max(fetchLimit * 5, 30);
        PageRequest pageable = PageRequest.of(0, candidateSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        Map<UUID, ProductCardResponse> collected = new LinkedHashMap<>();
        appendAlternatives(collected, source, allowedSellers, minBand, maxBand, pageable, fetchLimit);
        if (collected.size() < fetchLimit) {
            appendAlternatives(collected, source, allowedSellers, null, null, pageable, fetchLimit);
        }
        return List.copyOf(collected.values());
    }

    private void appendAlternatives(
            Map<UUID, ProductCardResponse> collected,
            Product source,
            List<UUID> allowedSellers,
            Long minPriceVnd,
            Long maxPriceVnd,
            Pageable pageable,
            int fetchLimit) {
        Specification<Product> spec = ProductSpecification.filterPublic(
                null, source.getCategoryId(), null, minPriceVnd, maxPriceVnd, allowedSellers);
        List<Product> candidates = productRepository.findAll(spec, pageable).getContent();
        Set<UUID> excluded = new HashSet<>(collected.keySet());
        excluded.add(source.getProductId());
        for (ProductCardResponse card : publicProductSupport.toInStockProductCardResponses(
                candidates, excluded, fetchLimit - collected.size())) {
            collected.putIfAbsent(card.getProductId(), card);
        }
    }

    static int clampLimit(Integer limit, int defaultValue) {
        return (limit != null && limit > 0) ? Math.min(limit, MAX_RECOMMEND_LIMIT) : defaultValue;
    }
}
