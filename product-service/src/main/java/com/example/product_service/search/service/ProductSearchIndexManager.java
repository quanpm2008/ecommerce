package com.example.product_service.search.service;

import com.example.product_service.search.config.ProductOpenSearchProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.mapping.Property;
import org.opensearch.client.opensearch._types.mapping.TypeMapping;
import org.opensearch.client.opensearch.indices.IndexSettings;
import org.opensearch.client.opensearch.indices.IndexSettingsAnalysis;
import org.opensearch.client.opensearch.indices.UpdateAliasesRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Ensures the versioned OpenSearch product index, Vietnamese P-37 analyzers, and read/write aliases exist.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
public class ProductSearchIndexManager implements ApplicationRunner {

    public static final String VI_FOLD_ANALYZER = "vi_fold";
    public static final String VI_FOLD_PREFIX_ANALYZER = "vi_fold_prefix";

    private final OpenSearchClient client;
    private final ProductOpenSearchProperties properties;
    private final ObjectProvider<ProductSearchReindexService> reindexServiceProvider;

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.getOpensearch().isBootstrapOnStartup()) {
            return;
        }
        try {
            ensureReady();
            if (properties.getOpensearch().isAutoReindexOnEmpty()) {
                triggerEmptyIndexBackfillAsync();
            }
        } catch (Exception ex) {
            log.warn("OpenSearch index bootstrap skipped or delayed: {}", ex.getMessage());
        }
    }

    private void triggerEmptyIndexBackfillAsync() {
        Thread.ofVirtual().name("opensearch-auto-reindex").start(() -> {
            for (int attempt = 1; attempt <= 6; attempt++) {
                try {
                    long count = client.count(c -> c.index(properties.getOpensearch().getIndexAliasRead())).count();
                    if (count > 0) {
                        return;
                    }
                    ProductSearchReindexService reindexService = reindexServiceProvider.getIfAvailable();
                    if (reindexService == null) {
                        return;
                    }
                    reindexService.reindexAll(false);
                    return;
                } catch (Exception ex) {
                    log.debug("Auto reindex attempt {} deferred: {}", attempt, ex.getMessage());
                    try {
                        Thread.sleep(10_000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
    }

    public void swapAliasesTo(String newIndexName) throws IOException {
        ProductOpenSearchProperties.OpenSearch os = properties.getOpensearch();
        Set<String> oldReadIndices = resolveAliasTargets(os.getIndexAliasRead());
        Set<String> oldWriteIndices = resolveAliasTargets(os.getIndexAliasWrite());

        UpdateAliasesRequest.Builder aliasUpdate = new UpdateAliasesRequest.Builder();
        for (String oldIndex : oldReadIndices) {
            if (!oldIndex.equals(newIndexName)) {
                aliasUpdate.actions(a -> a.remove(r -> r.index(oldIndex).alias(os.getIndexAliasRead())));
            }
        }
        for (String oldIndex : oldWriteIndices) {
            if (!oldIndex.equals(newIndexName)) {
                aliasUpdate.actions(a -> a.remove(r -> r.index(oldIndex).alias(os.getIndexAliasWrite())));
            }
        }
        aliasUpdate.actions(a -> a.add(add -> add.index(newIndexName).alias(os.getIndexAliasRead())));
        aliasUpdate.actions(a -> a.add(add -> add.index(newIndexName).alias(os.getIndexAliasWrite())));
        client.indices().updateAliases(aliasUpdate.build());

        Set<String> obsoleteIndices = new LinkedHashSet<>(oldReadIndices);
        obsoleteIndices.addAll(oldWriteIndices);
        obsoleteIndices.remove(newIndexName);
        for (String obsolete : obsoleteIndices) {
            try {
                client.indices().delete(d -> d.index(obsolete));
                log.info("Deleted old OpenSearch index {} after alias swap to {}", obsolete, newIndexName);
            } catch (IOException | RuntimeException ex) {
                if (!OpenSearchErrors.isConflictOrNotFound(ex, 404)) {
                    log.warn("Could not delete obsolete OpenSearch index {}: {}", obsolete, ex.getMessage());
                }
            }
        }
    }

    private Set<String> resolveAliasTargets(String aliasName) throws IOException {
        try {
            var response = client.indices().getAlias(a -> a.name(aliasName));
            return new LinkedHashSet<>(response.result().keySet());
        } catch (IOException | RuntimeException ex) {
            if (OpenSearchErrors.isConflictOrNotFound(ex, 404)) {
                return Set.of();
            }
            if (ex instanceof IOException ioEx) {
                throw ioEx;
            }
            throw (RuntimeException) ex;
        }
    }

    public void ensureReady() throws IOException {
        ProductOpenSearchProperties.OpenSearch os = properties.getOpensearch();
        boolean readAliasExists = client.indices().existsAlias(a -> a.name(os.getIndexAliasRead())).value();
        boolean writeAliasExists = client.indices().existsAlias(a -> a.name(os.getIndexAliasWrite())).value();
        if (readAliasExists && writeAliasExists) {
            return;
        }

        String indexName = os.getIndexName();
        boolean indexExists = client.indices().exists(e -> e.index(indexName)).value();
        if (!indexExists) {
            createProductIndex(indexName);
            log.info("Created OpenSearch index {}", indexName);
        }

        UpdateAliasesRequest.Builder aliasUpdate = new UpdateAliasesRequest.Builder();
        if (!readAliasExists) {
            aliasUpdate.actions(a -> a.add(add -> add.index(indexName).alias(os.getIndexAliasRead())));
        }
        if (!writeAliasExists) {
            aliasUpdate.actions(a -> a.add(add -> add.index(indexName).alias(os.getIndexAliasWrite())));
        }
        client.indices().updateAliases(aliasUpdate.build());
        log.info("Attached aliases {} / {} to OpenSearch index {}",
                os.getIndexAliasRead(), os.getIndexAliasWrite(), indexName);
    }

    public void createProductIndex(String indexName) throws IOException {
        ProductOpenSearchProperties.OpenSearch os = properties.getOpensearch();

        IndexSettingsAnalysis analysis = IndexSettingsAnalysis.of(a -> a
                .charFilter("vi_d_mapping", cf -> cf.definition(d -> d.mapping(m -> m
                        .mappings(List.of("đ => d", "Đ => D")))))
                .filter("vi_edge_ngram", tf -> tf.definition(d -> d.edgeNgram(eg -> eg
                        .minGram(1)
                        .maxGram(20))))
                .analyzer(VI_FOLD_ANALYZER, an -> an.custom(c -> c
                        .charFilter("vi_d_mapping")
                        .tokenizer("standard")
                        .filter("lowercase", "asciifolding")))
                .analyzer(VI_FOLD_PREFIX_ANALYZER, an -> an.custom(c -> c
                        .charFilter("vi_d_mapping")
                        .tokenizer("standard")
                        .filter("lowercase", "asciifolding", "vi_edge_ngram")))
        );

        IndexSettings settings = IndexSettings.of(s -> s
                .numberOfShards(String.valueOf(os.getNumberOfShards()))
                .numberOfReplicas(String.valueOf(os.getNumberOfReplicas()))
                .refreshInterval(t -> t.time("1s"))
                .analysis(analysis)
        );

        TypeMapping mappings = TypeMapping.of(m -> m
                .properties("productId", Property.of(p -> p.keyword(k -> k)))
                .properties("productName", Property.of(p -> p.text(t -> t
                        .analyzer(VI_FOLD_ANALYZER)
                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))
                        .fields("prefix", f -> f.text(pt -> pt
                                .analyzer(VI_FOLD_PREFIX_ANALYZER)
                                .searchAnalyzer(VI_FOLD_ANALYZER))))))
                .properties("description", Property.of(p -> p.text(t -> t.analyzer(VI_FOLD_ANALYZER))))
                .properties("categoryId", Property.of(p -> p.keyword(k -> k)))
                .properties("categoryName", Property.of(p -> p.text(t -> t
                        .analyzer(VI_FOLD_ANALYZER)
                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256))))))
                .properties("sellerId", Property.of(p -> p.keyword(k -> k)))
                .properties("sellerName", Property.of(p -> p.text(t -> t
                        .analyzer(VI_FOLD_ANALYZER)
                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256))))))
                .properties("priceVnd", Property.of(p -> p.long_(l -> l)))
                .properties("status", Property.of(p -> p.keyword(k -> k)))
                .properties("sellerSellable", Property.of(p -> p.boolean_(b -> b)))
                .properties("coverMediaKey", Property.of(p -> p.keyword(k -> k.index(false))))
                .properties("ratingAverage", Property.of(p -> p.double_(d -> d)))
                .properties("ratingCount", Property.of(p -> p.long_(l -> l)))
                .properties("createdAt", Property.of(p -> p.date(d -> d)))
                .properties("updatedAt", Property.of(p -> p.date(d -> d)))
        );

        client.indices().create(c -> c
                .index(indexName)
                .settings(settings)
                .mappings(mappings));
    }
}
