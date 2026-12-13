package com.example.product_service.search.service;

import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.Conflicts;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.Script;
import org.opensearch.client.opensearch._types.VersionType;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.IndexRequest;
import org.opensearch.client.opensearch.core.UpdateByQueryRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Synchronizes product and seller projections into OpenSearch with external-version ordering protection.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
public class ProductSearchIndexer {

    private final OpenSearchClient client;
    private final ProductOpenSearchProperties properties;
    private final ProductSearchDocumentAssembler assembler;

    public void indexProduct(UUID productId, Long externalVersion) {
        Optional<ProductSearchDocument> maybeDoc = assembler.assemble(productId);
        try {
            if (maybeDoc.isEmpty()) {
                deleteProduct(productId, externalVersion);
                return;
            }
            ProductSearchDocument doc = maybeDoc.get();
            IndexRequest.Builder<ProductSearchDocument> builder = new IndexRequest.Builder<ProductSearchDocument>()
                    .index(properties.getOpensearch().getIndexAliasWrite())
                    .id(productId.toString())
                    .document(doc);
            if (externalVersion != null && externalVersion > 0) {
                builder.versionType(VersionType.External).version(externalVersion);
            }
            client.index(builder.build());
        } catch (IOException | RuntimeException ex) {
            if (OpenSearchErrors.isConflictOrNotFound(ex, 409)) {
                log.debug("Skipped stale OpenSearch update for product {} at version {}", productId, externalVersion);
                return;
            }
            throw new IllegalStateException("Failed to index product " + productId + " in OpenSearch", ex);
        }
    }

    public void deleteProduct(UUID productId, Long externalVersion) {
        try {
            client.delete(d -> {
                d.index(properties.getOpensearch().getIndexAliasWrite())
                        .id(productId.toString());
                if (externalVersion != null && externalVersion > 0) {
                    d.versionType(VersionType.External).version(externalVersion);
                }
                return d;
            });
        } catch (IOException | RuntimeException ex) {
            if (OpenSearchErrors.isConflictOrNotFound(ex, 404, 409)) {
                return;
            }
            throw new IllegalStateException("Failed to delete product " + productId + " from OpenSearch", ex);
        }
    }

    public void updateSellerProjection(UUID sellerId, boolean sellerSellable, String sellerName) {
        Map<String, JsonData> params = new HashMap<>();
        params.put("sellable", JsonData.of(sellerSellable));
        StringBuilder source = new StringBuilder("ctx._source.sellerSellable = params.sellable;");
        if (sellerName != null && !sellerName.isBlank()) {
            params.put("sellerName", JsonData.of(sellerName));
            source.append(" ctx._source.sellerName = params.sellerName;");
        }

        Script script = Script.of(s -> s.inline(i -> i
                .lang("painless")
                .source(source.toString())
                .params(params)));

        UpdateByQueryRequest request = UpdateByQueryRequest.of(u -> u
                .index(properties.getOpensearch().getIndexAliasWrite())
                .query(q -> q.term(t -> t.field("sellerId").value(FieldValue.of(sellerId.toString()))))
                .script(script)
                .conflicts(Conflicts.Proceed)
                .refresh(true));
        try {
            client.updateByQuery(request);
        } catch (IOException ioEx) {
            throw new IllegalStateException("Failed to update seller projection in OpenSearch for seller " + sellerId, ioEx);
        }
    }

    public int bulkIndex(String targetIndexOrAlias, List<ProductSearchDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return 0;
        }
        BulkRequest.Builder bulk = new BulkRequest.Builder();
        for (ProductSearchDocument doc : docs) {
            bulk.operations(op -> op.index(idx -> idx
                    .index(targetIndexOrAlias)
                    .id(doc.productId().toString())
                    .document(doc)));
        }
        try {
            BulkResponse response = client.bulk(bulk.build());
            if (response.errors()) {
                long failed = response.items().stream().filter(item -> item.error() != null).count();
                throw new IllegalStateException("OpenSearch bulk index failed for " + failed + " items");
            }
            return docs.size();
        } catch (IOException ioEx) {
            throw new IllegalStateException("Failed to bulk index products into " + targetIndexOrAlias, ioEx);
        }
    }
}
