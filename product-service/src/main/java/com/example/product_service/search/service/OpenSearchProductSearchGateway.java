package com.example.product_service.search.service;

import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.media.service.S3MediaStorage;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.service.PublicProductSupport;
import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchCriteria;
import com.example.product_service.search.dto.ProductSearchDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.SortOptions;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.FunctionBoostMode;
import org.opensearch.client.opensearch._types.query_dsl.FunctionScore;
import org.opensearch.client.opensearch._types.query_dsl.FunctionScoreMode;
import org.opensearch.client.opensearch._types.query_dsl.Operator;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.SearchRequest;
import org.opensearch.client.opensearch.core.SearchResponse;
import org.opensearch.client.opensearch.core.search.Hit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Primary OpenSearch implementation of {@link ProductSearchGateway} supporting P-37 search, G-06 filter,
 * global sorting, more-like-this recommendations, and category/price alternatives with live stock enrichment.
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
public class OpenSearchProductSearchGateway implements ProductSearchGateway {

    private static final String DEFAULT_SELLER_NAME = "Gian hàng";
    private static final String IN_STOCK = "IN_STOCK";
    private static final int SOLD_SORT_CANDIDATE_WINDOW = 1000;
    private static final Set<String> SORTABLE_FIELDS = Set.of("createdAt", "priceVnd", "ratingAverage", "_score");

    private final OpenSearchClient client;
    private final ProductOpenSearchProperties properties;
    private final OrderInventoryClientAdapter orderInventoryClientAdapter;
    private final S3MediaStorage s3MediaStorage;
    private final PublicProductSupport publicProductSupport;
    private final PostgresProductSearchGateway postgresFallback;

    @Override
    public Page<ProductCardResponse> searchPublicProducts(ProductSearchCriteria criteria, Pageable pageable) {
        return executeWithFallback(
                () -> doSearchPublic(criteria, pageable),
                () -> postgresFallback.searchPublicProducts(criteria, pageable),
                "searchPublicProducts");
    }

    @Override
    public List<ProductCardResponse> getRelatedProducts(UUID productId, Integer limit) {
        return executeWithFallback(
                () -> doGetRelated(productId, limit),
                () -> postgresFallback.getRelatedProducts(productId, limit),
                "getRelatedProducts");
    }

    @Override
    public List<ProductCardResponse> getAlternativeProducts(UUID productId, Integer limit) {
        return executeWithFallback(
                () -> doGetAlternatives(productId, limit),
                () -> postgresFallback.getAlternativeProducts(productId, limit),
                "getAlternativeProducts");
    }

    private Page<ProductCardResponse> doSearchPublic(ProductSearchCriteria criteria, Pageable pageable) throws IOException {
        List<UUID> eligibleSoldIds = null;
        Map<UUID, Long> cachedSoldCounts = null;
        if (criteria.minSoldCount() != null && criteria.minSoldCount() > 0) {
            cachedSoldCounts = orderInventoryClientAdapter.getCachedSoldCountMap();
            long threshold = criteria.minSoldCount();
            eligibleSoldIds = cachedSoldCounts.entrySet().stream()
                    .filter(entry -> entry.getValue() >= threshold)
                    .map(Map.Entry::getKey)
                    .toList();
            if (eligibleSoldIds.isEmpty()) {
                return new PageImpl<>(Collections.emptyList(), pageable, 0L);
            }
        }

        Sort.Order soldSort = pageable.getSort() != null ? pageable.getSort().getOrderFor("soldCount") : null;
        if (soldSort != null) {
            return doSearchSortedBySoldCount(criteria, pageable, soldSort.isDescending(), eligibleSoldIds, cachedSoldCounts);
        }
        BoolQuery.Builder bool = buildCriteriaBool(criteria, eligibleSoldIds);
        int size = pageable.getPageSize();
        int from = Math.multiplyExact(pageable.getPageNumber(), size);
        SearchRequest request = SearchRequest.of(s -> s
                .index(properties.getOpensearch().getIndexAliasRead())
                .query(q -> q.bool(bool.build()))
                .sort(buildSortOptions(pageable.getSort()))
                .from(from)
                .size(size)
                .trackTotalHits(t -> t.enabled(true)));
        SearchResponse<ProductSearchDocument> response = client.search(request, ProductSearchDocument.class);
        List<ProductSearchDocument> docs = extractDocs(response);
        List<ProductCardResponse> cards = cachedSoldCounts != null ? enrichCards(docs, cachedSoldCounts) : enrichCards(docs);
        long totalHits = response.hits().total() != null ? response.hits().total().value() : cards.size();
        return new PageImpl<>(cards, pageable, totalHits);
    }

    private Page<ProductCardResponse> doSearchSortedBySoldCount(
            ProductSearchCriteria criteria,
            Pageable pageable,
            boolean descending,
            List<UUID> eligibleSoldIds,
            Map<UUID, Long> preloadedSoldCounts) throws IOException {
        BoolQuery.Builder bool = buildCriteriaBool(criteria, eligibleSoldIds);
        SearchRequest request = SearchRequest.of(s -> s
                .index(properties.getOpensearch().getIndexAliasRead())
                .query(q -> q.bool(bool.build()))
                .sort(SortOptions.of(so -> so.field(f -> f.field("ratingAverage").order(SortOrder.Desc))))
                .sort(SortOptions.of(so -> so.field(f -> f.field("createdAt").order(SortOrder.Desc))))
                .sort(SortOptions.of(so -> so.field(f -> f.field("productId").order(SortOrder.Asc))))
                .from(0)
                .size(SOLD_SORT_CANDIDATE_WINDOW)
                .trackTotalHits(t -> t.enabled(true)));
        SearchResponse<ProductSearchDocument> response = client.search(request, ProductSearchDocument.class);
        List<ProductSearchDocument> docs = extractDocs(response);
        long totalHits = response.hits().total() != null ? response.hits().total().value() : docs.size();
        if (docs.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalHits);
        }

        Map<UUID, Long> soldCounts = preloadedSoldCounts != null
                ? preloadedSoldCounts
                : orderInventoryClientAdapter.getCachedSoldCountMap();
        Comparator<ProductSearchDocument> bySold = Comparator.comparingLong(
                (ProductSearchDocument d) -> soldCounts.getOrDefault(d.productId(), 0L));
        if (descending) {
            bySold = bySold.reversed();
        }
        Comparator<ProductSearchDocument> fullOrder = bySold
                .thenComparing((ProductSearchDocument d) -> d.ratingAverage() != null ? d.ratingAverage() : 0.0, Comparator.reverseOrder())
                .thenComparing((ProductSearchDocument d) -> d.createdAt(), Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing((ProductSearchDocument d) -> d.productId() != null ? d.productId().toString() : "");

        List<ProductSearchDocument> sorted = docs.stream().sorted(fullOrder).toList();
        int size = pageable.getPageSize();
        int from = Math.multiplyExact(pageable.getPageNumber(), size);
        if (from >= sorted.size()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalHits);
        }
        List<ProductSearchDocument> slice = sorted.subList(from, Math.min(from + size, sorted.size()));
        List<ProductCardResponse> cards = enrichCards(slice, soldCounts);
        return new PageImpl<>(cards, pageable, totalHits);
    }

    private List<ProductCardResponse> doGetRelated(UUID productId, Integer limit) throws IOException {
        SourceContext source = requireSellableSource(productId);
        int fetchLimit = PostgresProductSearchGateway.clampLimit(limit, 8);
        int candidateSize = Math.max(fetchLimit * 2, 16);

        BoolQuery.Builder bool = baseSellableFilter(productId);
        bool.should(s -> s.moreLikeThis(mlt -> {
            mlt.fields("productName", "description")
                    .minTermFreq(1)
                    .minDocFreq(1);
            if (source.indexedInOpenSearch()) {
                mlt.like(l -> l.document(d -> d
                        .index(properties.getOpensearch().getIndexAliasRead())
                        .id(productId.toString())));
            } else {
                String seedText = source.description() != null
                        ? source.productName() + " " + source.description()
                        : source.productName();
                mlt.like(l -> l.text(seedText));
            }
            return mlt;
        }));
        if (source.categoryId() != null) {
            bool.should(s -> s.term(t -> t.field("categoryId")
                    .value(FieldValue.of(source.categoryId().toString()))
                    .boost(2.0f)));
        }
        bool.minimumShouldMatch("1");

        SearchRequest request = SearchRequest.of(s -> s
                .index(properties.getOpensearch().getIndexAliasRead())
                .query(q -> q.bool(bool.build()))
                .sort(SortOptions.of(so -> so.score(sc -> sc.order(SortOrder.Desc))))
                .sort(SortOptions.of(so -> so.field(f -> f.field("createdAt").order(SortOrder.Desc))))
                .size(candidateSize));

        List<ProductSearchDocument> docs = extractDocs(client.search(request, ProductSearchDocument.class));
        if (docs.isEmpty()) {
            return Collections.emptyList();
        }
        return enrichCards(docs).stream()
                .sorted(Comparator.comparingInt(c -> IN_STOCK.equals(c.getStockStatus()) ? 0 : 1))
                .limit(fetchLimit)
                .toList();
    }

    private List<ProductCardResponse> doGetAlternatives(UUID productId, Integer limit) throws IOException {
        SourceContext source = requireSellableSource(productId);
        int fetchLimit = PostgresProductSearchGateway.clampLimit(limit, 6);
        int candidateSize = Math.max(fetchLimit * 5, 30);

        long price = source.priceVnd() != null ? source.priceVnd() : 0L;
        long minBand = Math.round(price * 0.7d);
        long maxBand = Math.round(price * 1.3d);

        BoolQuery.Builder filterBool = baseSellableFilter(productId);
        if (source.categoryId() != null) {
            filterBool.filter(f -> f.term(t -> t.field("categoryId")
                    .value(FieldValue.of(source.categoryId().toString()))));
        }

        Query baseQuery = Query.of(q -> q.bool(filterBool.build()));
        FunctionScore bandBoost = FunctionScore.of(fn -> fn
                .filter(f -> f.range(r -> r.field("priceVnd")
                        .gte(JsonData.of(minBand))
                        .lte(JsonData.of(maxBand))))
                .weight(10.0d));

        SearchRequest request = SearchRequest.of(s -> s
                .index(properties.getOpensearch().getIndexAliasRead())
                .query(q -> q.functionScore(fs -> fs
                        .query(baseQuery)
                        .functions(bandBoost)
                        .scoreMode(FunctionScoreMode.Sum)
                        .boostMode(FunctionBoostMode.Sum)))
                .sort(SortOptions.of(so -> so.score(sc -> sc.order(SortOrder.Desc))))
                .sort(SortOptions.of(so -> so.field(f -> f.field("createdAt").order(SortOrder.Desc))))
                .size(candidateSize));

        List<ProductSearchDocument> docs = extractDocs(client.search(request, ProductSearchDocument.class));
        if (docs.isEmpty()) {
            return Collections.emptyList();
        }

        List<UUID> candidateIds = docs.stream().map(ProductSearchDocument::productId).toList();
        Map<UUID, Integer> availabilityMap = orderInventoryClientAdapter.getCachedAvailabilityMap(candidateIds);
        List<ProductSearchDocument> inStockDocs = docs.stream()
                .filter(d -> availabilityMap.getOrDefault(d.productId(), 0) > 0)
                .limit(fetchLimit)
                .toList();
        if (inStockDocs.isEmpty()) {
            return Collections.emptyList();
        }
        Map<UUID, Long> soldCounts = orderInventoryClientAdapter.getCachedSoldCountMap();
        return enrichCards(inStockDocs, soldCounts);
    }

    private SourceContext requireSellableSource(UUID productId) throws IOException {
        GetResponse<ProductSearchDocument> getResponse = client.get(g -> g
                        .index(properties.getOpensearch().getIndexAliasRead())
                        .id(productId.toString()),
                ProductSearchDocument.class);
        if (getResponse.found() && getResponse.source() != null) {
            ProductSearchDocument doc = getResponse.source();
            if (!ProductStatus.SELLING.name().equals(doc.status())
                    || !publicProductSupport.filterLiveSellableSellers(List.of(doc.sellerId())).contains(doc.sellerId())) {
                throw new ProductNotFoundException("Sản phẩm không còn bán hoặc không tồn tại: " + productId);
            }
            return new SourceContext(doc.productName(), doc.description(), doc.categoryId(), doc.priceVnd(), true);
        }
        Product product = publicProductSupport.requireSellablePublicProduct(productId);
        return new SourceContext(
                product.getProductName(), product.getDescription(), product.getCategoryId(), product.getPriceVnd(), false);
    }

    private BoolQuery.Builder baseSellableFilter(UUID excludedProductId) {
        BoolQuery.Builder bool = new BoolQuery.Builder();
        bool.filter(f -> f.term(t -> t.field("status").value(FieldValue.of(ProductStatus.SELLING.name()))));
        bool.filter(f -> f.term(t -> t.field("sellerSellable").value(FieldValue.TRUE)));
        if (excludedProductId != null) {
            bool.mustNot(m -> m.term(t -> t.field("productId").value(FieldValue.of(excludedProductId.toString()))));
        }
        return bool;
    }

    SearchRequest buildSearchRequest(ProductSearchCriteria criteria, Pageable pageable) {
        BoolQuery.Builder bool = buildCriteriaBool(criteria, null);

        int size = pageable.getPageSize();
        int from = Math.multiplyExact(pageable.getPageNumber(), size);
        return SearchRequest.of(s -> s
                .index(properties.getOpensearch().getIndexAliasRead())
                .query(q -> q.bool(bool.build()))
                .sort(buildSortOptions(pageable.getSort()))
                .from(from)
                .size(size)
                .trackTotalHits(t -> t.enabled(true)));
    }

    private BoolQuery.Builder buildCriteriaBool(ProductSearchCriteria criteria, List<UUID> eligibleSoldIds) {
        BoolQuery.Builder bool = baseSellableFilter(null);

        if (eligibleSoldIds != null) {
            List<FieldValue> idValues = eligibleSoldIds.stream()
                    .map(id -> FieldValue.of(id.toString()))
                    .toList();
            bool.filter(f -> f.terms(t -> t.field("productId").terms(tv -> tv.value(idValues))));
        }
        if (criteria.categoryId() != null) {
            bool.filter(f -> f.term(t -> t.field("categoryId")
                    .value(FieldValue.of(criteria.categoryId().toString()))));
        }
        if (criteria.sellerId() != null) {
            bool.filter(f -> f.term(t -> t.field("sellerId")
                    .value(FieldValue.of(criteria.sellerId().toString()))));
        }
        if (criteria.minPriceVnd() != null || criteria.maxPriceVnd() != null) {
            bool.filter(f -> f.range(r -> {
                r.field("priceVnd");
                if (criteria.minPriceVnd() != null) {
                    r.gte(JsonData.of(criteria.minPriceVnd()));
                }
                if (criteria.maxPriceVnd() != null) {
                    r.lte(JsonData.of(criteria.maxPriceVnd()));
                }
                return r;
            }));
        }
        if (criteria.minRating() != null && criteria.minRating() > 0) {
            bool.filter(f -> f.range(r -> r.field("ratingAverage").gte(JsonData.of(criteria.minRating()))));
            bool.filter(f -> f.range(r -> r.field("ratingCount").gte(JsonData.of(1))));
        }

        if (criteria.query() != null && !criteria.query().trim().isEmpty()) {
            String trimmed = criteria.query().trim();
            BoolQuery.Builder keyword = new BoolQuery.Builder()
                    .should(s -> s.match(m -> m
                            .field("productName")
                            .query(FieldValue.of(trimmed))
                            .operator(Operator.And)
                            .boost(3.0f)))
                    .should(s -> s.match(m -> m
                            .field("productName.prefix")
                            .query(FieldValue.of(trimmed))
                            .operator(Operator.And)
                            .boost(2.0f)))
                    .should(s -> s.matchPhrasePrefix(mpp -> mpp
                            .field("productName")
                            .query(trimmed)
                            .boost(1.5f)))
                    .minimumShouldMatch("1");
            if (trimmed.length() >= 4) {
                keyword.should(s -> s.match(m -> m
                        .field("productName")
                        .query(FieldValue.of(trimmed))
                        .operator(Operator.And)
                        .fuzziness("AUTO")
                        .prefixLength(1)
                        .boost(1.0f)));
            }
            bool.must(q -> q.bool(keyword.build()));
        }

        return bool;
    }

    private List<SortOptions> buildSortOptions(Sort sort) {
        List<SortOptions> options = new ArrayList<>();
        if (sort != null && sort.isSorted()) {
            for (Sort.Order order : sort) {
                String property = order.getProperty();
                if (!SORTABLE_FIELDS.contains(property)) {
                    continue;
                }
                SortOrder direction = order.isAscending() ? SortOrder.Asc : SortOrder.Desc;
                if ("_score".equals(property)) {
                    options.add(SortOptions.of(s -> s.score(sc -> sc.order(direction))));
                } else {
                    options.add(SortOptions.of(s -> s.field(f -> f.field(property).order(direction))));
                }
            }
        }
        if (options.isEmpty()) {
            options.add(SortOptions.of(s -> s.field(f -> f.field("createdAt").order(SortOrder.Desc))));
        }
        options.add(SortOptions.of(s -> s.field(f -> f.field("productId").order(SortOrder.Asc))));
        return options;
    }

    private List<ProductSearchDocument> extractDocs(SearchResponse<ProductSearchDocument> response) {
        return response.hits().hits().stream()
                .map(Hit::source)
                .filter(Objects::nonNull)
                .toList();
    }

    private List<ProductCardResponse> enrichCards(List<ProductSearchDocument> docs) {
        if (docs.isEmpty()) {
            return Collections.emptyList();
        }
        return enrichCards(docs, orderInventoryClientAdapter.getCachedSoldCountMap());
    }

    private List<ProductCardResponse> enrichCards(List<ProductSearchDocument> docs, Map<UUID, Long> soldCounts) {
        if (docs.isEmpty()) {
            return Collections.emptyList();
        }
        List<UUID> sellerIds = docs.stream().map(ProductSearchDocument::sellerId).filter(Objects::nonNull).distinct().toList();
        Set<UUID> liveSellableSellerIds = publicProductSupport.filterLiveSellableSellers(sellerIds);
        List<ProductSearchDocument> liveDocs = docs.stream()
                .filter(doc -> liveSellableSellerIds.contains(doc.sellerId()))
                .toList();
        if (liveDocs.isEmpty()) {
            return Collections.emptyList();
        }
        List<UUID> productIds = liveDocs.stream().map(ProductSearchDocument::productId).toList();
        Map<UUID, Integer> availabilityMap = orderInventoryClientAdapter.getCachedAvailabilityMap(productIds);
        Map<UUID, String> sellerNames = publicProductSupport.getPublicCardSellerNames(
                liveSellableSellerIds.stream().toList());
        return liveDocs.stream()
                .map(doc -> toCardResponse(
                        doc,
                        availabilityMap.getOrDefault(doc.productId(), 0),
                        soldCounts.getOrDefault(doc.productId(), 0L),
                        sellerNames.getOrDefault(doc.sellerId(), DEFAULT_SELLER_NAME)))
                .toList();
    }

    private ProductCardResponse toCardResponse(
            ProductSearchDocument doc, int availableQty, long soldCount, String sellerName) {
        return ProductCardResponse.builder()
                .productId(doc.productId())
                .productName(doc.productName())
                .priceVnd(doc.priceVnd())
                .coverImageUrl(s3MediaStorage.resolveReadUrl(doc.coverMediaKey()))
                .ratingAverage(doc.ratingAverage() != null ? doc.ratingAverage() : 0.0)
                .ratingCount(doc.ratingCount() != null ? doc.ratingCount() : 0L)
                .soldCount(soldCount)
                .stockStatus(availableQty > 0 ? IN_STOCK : "OUT_OF_STOCK")
                .sellerId(doc.sellerId())
                .sellerName(sellerName)
                .build();
    }

    private <T> T executeWithFallback(ThrowingSupplier<T> primary, Supplier<T> fallback, String action) {
        try {
            return primary.get();
        } catch (ProductNotFoundException notFound) {
            throw notFound;
        } catch (RuntimeException | IOException ex) {
            if (!properties.isFallbackToPostgresOnError()) {
                throw new IllegalStateException("OpenSearch execution failed for " + action, ex);
            }
            log.warn("OpenSearch {} failed ({}), falling back to PostgreSQL", action, ex.getMessage());
            return fallback.get();
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws IOException;
    }

    private record SourceContext(
            String productName,
            String description,
            UUID categoryId,
            Long priceVnd,
            boolean indexedInOpenSearch) {
    }
}
