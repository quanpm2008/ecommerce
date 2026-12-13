package com.example.product_service.search.service;

import com.example.product_service.product.entity.Product;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * Performs keyset-paginated full catalog backfill and zero-downtime alias-swap reindexing into OpenSearch.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
public class ProductSearchReindexService {

    private static final int BATCH_SIZE = 500;

    private final ProductRepository productRepository;
    private final ProductSearchDocumentAssembler assembler;
    private final ProductSearchIndexer indexer;
    private final ProductSearchIndexManager indexManager;
    private final ProductOpenSearchProperties properties;
    private final OpenSearchClient client;

    public ReindexResult reindexAll(boolean zeroDowntime) {
        try {
            ProductOpenSearchProperties.OpenSearch os = properties.getOpensearch();
            String targetIndex;
            if (zeroDowntime) {
                targetIndex = os.getIndexName() + "_" + System.currentTimeMillis();
                indexManager.createProductIndex(targetIndex);
            } else {
                indexManager.ensureReady();
                targetIndex = os.getIndexAliasWrite();
            }

            long totalIndexed = 0;
            UUID lastId = null;
            while (true) {
                List<Product> batch = lastId == null
                        ? productRepository.findAllByOrderByProductIdAsc(PageRequest.of(0, BATCH_SIZE))
                        : productRepository.findByProductIdGreaterThanOrderByProductIdAsc(lastId, PageRequest.of(0, BATCH_SIZE));
                if (batch.isEmpty()) {
                    break;
                }
                List<ProductSearchDocument> docs = assembler.assembleBatch(batch);
                totalIndexed += indexer.bulkIndex(targetIndex, docs);
                lastId = batch.getLast().getProductId();
            }

            client.indices().refresh(r -> r.index(targetIndex));
            if (zeroDowntime) {
                indexManager.swapAliasesTo(targetIndex);
            }
            log.info("Completed OpenSearch product reindex into {} ({} documents, zeroDowntime={})",
                    targetIndex, totalIndexed, zeroDowntime);
            return new ReindexResult(targetIndex, totalIndexed, zeroDowntime);
        } catch (IOException ioEx) {
            throw new IllegalStateException("Failed to reindex products into OpenSearch", ioEx);
        }
    }

    public record ReindexResult(String targetIndex, long indexedCount, boolean aliasesSwapped) {
    }
}
