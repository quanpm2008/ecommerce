package com.example.product_service.ai.service;

import com.example.product_service.ai.client.AiProviderClient;
import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.dto.AiSearchRequest;
import com.example.product_service.ai.dto.AiSearchResponse;
import com.example.product_service.ai.dto.AppliedAiFiltersDto;
import com.example.product_service.ai.dto.CategoryOption;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.common.RequestContextAsync;
import com.example.product_service.common.response.ApiPageResponse;
import com.example.product_service.common.response.PageMetaResponse;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.repository.specification.ProductSpecification;
import com.example.product_service.product.service.ProductService;
import com.example.product_service.product.service.PublicProductSupport;
import com.example.product_service.product.validator.VietnameseTextNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/**
 * Executes Hybrid Smart Search combining Gemini intent parsing, pgvector semantic similarity,
 * and P-37 normalized-name keyword search via Reciprocal Rank Fusion (RRF), with safe fallback.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductAiSearchService {

    private static final double RRF_K = 60.0d;
    private static final double WEIGHT_KEYWORD = 0.4d;
    private static final double WEIGHT_VECTOR = 0.6d;
    private static final Pattern DIGIT_OR_PRICE_HINT = Pattern.compile(
            "(\\d+|\\b(duoi|tren|khoang|tam|trieu|ngan|nghin|vnd|gia|re)\\b)");

    private final ProductService productService;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final ProductVectorJdbcRepository vectorJdbcRepository;
    private final PublicProductSupport publicProductSupport;
    private final AiProviderClient aiProviderClient;
    private final AiProperties aiProperties;

    public AiSearchResponse aiSearch(AiSearchRequest request) {
        String rawQuery = request.getQuery() != null ? request.getQuery().trim() : "";
        int page = request.getPage() != null ? request.getPage() : 1;
        int size = request.getSize() != null ? request.getSize() : 20;

        if (request.getMinPriceVnd() != null && request.getMaxPriceVnd() != null
                && request.getMinPriceVnd() > request.getMaxPriceVnd()) {
            throw new IllegalArgumentException("minPriceVnd không được lớn hơn maxPriceVnd");
        }
        if (page < 1) {
            throw new IllegalArgumentException("page phải >= 1");
        }
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("size phải trong khoảng 1..100");
        }

        Pageable defaultPageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        if (rawQuery.isEmpty()) {
            return fallbackResponse(request, null, defaultPageable, false);
        }

        if (!aiProviderClient.isAvailable()) {
            return fallbackResponse(request, rawQuery, defaultPageable, true);
        }

        List<UUID> allowedSellers = publicProductSupport.resolveAllowedSellers(request.getSellerId());
        if (allowedSellers.isEmpty()) {
            return emptyResponse(rawQuery, request, page, size, false);
        }

        try {
            return executeHybridSearch(rawQuery, request, allowedSellers, page, size);
        } catch (RuntimeException ex) {
            log.warn("AI search failed, falling back to standard P-37 search: {}", ex.getMessage());
            return fallbackResponse(request, rawQuery, defaultPageable, true);
        }
    }

    private AiSearchResponse executeHybridSearch(
            String rawQuery,
            AiSearchRequest request,
            List<UUID> allowedSellers,
            int page,
            int size) {
        boolean callIntent = shouldParseIntent(rawQuery, request);
        ParsedSearchIntent intent = new ParsedSearchIntent(rawQuery, null, null, null);
        if (callIntent) {
            List<CategoryOption> categories = categoryRepository.findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE)
                    .stream()
                    .map(c -> new CategoryOption(c.getCategoryId(), c.getCategoryName()))
                    .toList();
            intent = aiProviderClient.parseSearchIntent(rawQuery, categories);
        }

        String semanticQuery = (intent.semanticQuery() != null && !intent.semanticQuery().isBlank())
                ? intent.semanticQuery().trim()
                : rawQuery;
        UUID effectiveCategoryId = request.getCategoryId() != null ? request.getCategoryId() : intent.categoryId();
        Long effectiveMinPrice = request.getMinPriceVnd() != null ? request.getMinPriceVnd() : intent.minPriceVnd();
        Long effectiveMaxPrice = request.getMaxPriceVnd() != null ? request.getMaxPriceVnd() : intent.maxPriceVnd();

        if (effectiveMinPrice != null && effectiveMaxPrice != null && effectiveMinPrice > effectiveMaxPrice) {
            // Only AI-inferred side could conflict because explicit min > max was already rejected.
            if (request.getMinPriceVnd() != null) {
                effectiveMaxPrice = null;
            } else {
                effectiveMinPrice = null;
            }
        }

        int candidateLimit = Math.min(100, Math.max(50, page * size * 2));

        final UUID finalCat = effectiveCategoryId;
        final Long finalMinPrice = effectiveMinPrice;
        final Long finalMaxPrice = effectiveMaxPrice;
        CompletableFuture<List<UUID>> keywordFuture = RequestContextAsync.supplyAsync(() -> findKeywordCandidates(
                semanticQuery, rawQuery, finalCat, request.getSellerId(),
                finalMinPrice, finalMaxPrice, allowedSellers, candidateLimit));

        float[] queryVector = aiProviderClient.embedText(semanticQuery, EmbeddingTaskType.RETRIEVAL_QUERY);
        List<UUID> vectorIds = vectorJdbcRepository.findNearestSellableProductIds(
                queryVector,
                allowedSellers,
                effectiveCategoryId,
                effectiveMinPrice,
                effectiveMaxPrice,
                aiProperties.getMaxVectorDistance(),
                candidateLimit);

        List<UUID> keywordIds;
        try {
            keywordIds = keywordFuture.join();
        } catch (CompletionException ce) {
            if (ce.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw ce;
        }

        List<UUID> fusedIds = fuseByRrf(keywordIds, vectorIds);
        int totalItems = fusedIds.size();
        int totalPages = totalItems == 0 ? 0 : (int) Math.ceil((double) totalItems / size);
        int fromIndex = Math.min((page - 1) * size, totalItems);
        int toIndex = Math.min(fromIndex + size, totalItems);

        List<ProductCardResponse> cards = Collections.emptyList();
        if (fromIndex < toIndex) {
            List<UUID> pageIds = fusedIds.subList(fromIndex, toIndex);
            cards = publicProductSupport.loadOrderedProductCards(pageIds);
        }

        return AiSearchResponse.builder()
                .items(cards)
                .meta(PageMetaResponse.of(page, size, (long) totalItems, totalPages))
                .appliedFilters(AppliedAiFiltersDto.builder()
                        .semanticQuery(semanticQuery)
                        .categoryId(effectiveCategoryId)
                        .minPriceVnd(effectiveMinPrice)
                        .maxPriceVnd(effectiveMaxPrice)
                        .intentParsedByAi(callIntent)
                        .build())
                .fallbackUsed(false)
                .build();
    }

    private List<UUID> findKeywordCandidates(
            String semanticQuery,
            String rawQuery,
            UUID categoryId,
            UUID sellerId,
            Long minPriceVnd,
            Long maxPriceVnd,
            List<UUID> allowedSellers,
            int limit) {
        Pageable candidatePageable = PageRequest.of(0, limit, Sort.by(Sort.Direction.DESC, "createdAt"));
        Specification<Product> spec = ProductSpecification.filterPublic(
                semanticQuery, categoryId, sellerId, minPriceVnd, maxPriceVnd, allowedSellers);
        List<UUID> ids = productRepository.findAll(spec, candidatePageable)
                .getContent()
                .stream()
                .map(Product::getProductId)
                .toList();
        if (ids.isEmpty() && !semanticQuery.equalsIgnoreCase(rawQuery)) {
            Specification<Product> rawSpec = ProductSpecification.filterPublic(
                    rawQuery, categoryId, sellerId, minPriceVnd, maxPriceVnd, allowedSellers);
            ids = productRepository.findAll(rawSpec, candidatePageable)
                    .getContent()
                    .stream()
                    .map(Product::getProductId)
                    .toList();
        }
        return ids;
    }

    static List<UUID> fuseByRrf(List<UUID> keywordIds, List<UUID> vectorIds) {
        Map<UUID, Double> scores = new LinkedHashMap<>();
        for (int i = 0; i < keywordIds.size(); i++) {
            UUID id = keywordIds.get(i);
            double contribution = WEIGHT_KEYWORD / (RRF_K + (i + 1));
            scores.merge(id, contribution, Double::sum);
        }
        for (int i = 0; i < vectorIds.size(); i++) {
            UUID id = vectorIds.get(i);
            double contribution = WEIGHT_VECTOR / (RRF_K + (i + 1));
            scores.merge(id, contribution, Double::sum);
        }
        return scores.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .map(Map.Entry::getKey)
                .toList();
    }

    static boolean shouldParseIntent(String query, AiSearchRequest request) {
        boolean allFiltersExplicit = request.getCategoryId() != null
                && request.getMinPriceVnd() != null
                && request.getMaxPriceVnd() != null;
        if (allFiltersExplicit) {
            return false;
        }
        String normalized = VietnameseTextNormalizer.normalize(query);
        if (normalized.isEmpty()) {
            return false;
        }
        String[] words = normalized.split("\\s+");
        if (words.length <= 2 && !DIGIT_OR_PRICE_HINT.matcher(normalized).find()) {
            return false;
        }
        return true;
    }

    private AiSearchResponse fallbackResponse(
            AiSearchRequest request,
            String query,
            Pageable pageable,
            boolean fallbackUsed) {
        ApiPageResponse<ProductCardResponse> standard = productService.searchPublicProducts(
                query,
                request.getCategoryId(),
                request.getSellerId(),
                request.getMinPriceVnd(),
                request.getMaxPriceVnd(),
                pageable);
        return AiSearchResponse.builder()
                .items(standard.getData())
                .meta(standard.getMeta())
                .appliedFilters(AppliedAiFiltersDto.builder()
                        .semanticQuery(query)
                        .categoryId(request.getCategoryId())
                        .minPriceVnd(request.getMinPriceVnd())
                        .maxPriceVnd(request.getMaxPriceVnd())
                        .intentParsedByAi(false)
                        .build())
                .fallbackUsed(fallbackUsed)
                .build();
    }

    private AiSearchResponse emptyResponse(
            String query, AiSearchRequest request, int page, int size, boolean fallbackUsed) {
        return AiSearchResponse.builder()
                .items(Collections.emptyList())
                .meta(PageMetaResponse.of(page, size, 0L, 0))
                .appliedFilters(AppliedAiFiltersDto.builder()
                        .semanticQuery(query)
                        .categoryId(request.getCategoryId())
                        .minPriceVnd(request.getMinPriceVnd())
                        .maxPriceVnd(request.getMaxPriceVnd())
                        .intentParsedByAi(false)
                        .build())
                .fallbackUsed(fallbackUsed)
                .build();
    }
}
