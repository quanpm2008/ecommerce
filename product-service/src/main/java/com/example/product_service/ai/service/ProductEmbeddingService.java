package com.example.product_service.ai.service;

import com.example.product_service.ai.client.AiProviderClient;
import com.example.product_service.ai.client.AiProviderException;
import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.entity.EmbeddingStatus;
import com.example.product_service.ai.entity.ProductEmbedding;
import com.example.product_service.ai.repository.ProductEmbeddingRepository;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Manages asynchronous product embedding synchronization and backfill.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductEmbeddingService {

    static final int MAX_RETRIES = 5;

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final ProductEmbeddingRepository embeddingRepository;
    private final ProductVectorJdbcRepository vectorJdbcRepository;
    private final AiProviderClient aiProviderClient;
    private final AiProperties properties;

    /**
     * Marks a product for re-embedding after its write transaction commits when its canonical content hash changed.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onProductChanged(ProductChangedEvent event) {
        if (event == null || event.productId() == null) {
            return;
        }
        enqueueIfContentChanged(event.productId());
    }

    @Transactional
    public void enqueueIfContentChanged(UUID productId) {
        Optional<Product> found = productRepository.findById(productId);
        if (found.isEmpty()) {
            if (embeddingRepository.existsById(productId)) {
                embeddingRepository.deleteById(productId);
            }
            return;
        }
        Product product = found.get();
        if (product.getStatus() == ProductStatus.REMOVED) {
            if (embeddingRepository.existsById(productId)) {
                embeddingRepository.deleteById(productId);
            }
            return;
        }
        if (product.getStatus() != ProductStatus.SELLING) {
            return;
        }
        String categoryName = categoryRepository.findById(product.getCategoryId())
                .map(Category::getCategoryName)
                .orElse("");
        String canonical = ProductContentHash.buildEmbeddingInput(
                product.getProductName(), categoryName, product.getDescription());
        String newHash = ProductContentHash.sha256(canonical);

        Optional<ProductEmbedding> existing = embeddingRepository.findById(productId);
        if (existing.isPresent()
                && existing.get().getStatus() == EmbeddingStatus.READY
                && newHash.equals(existing.get().getContentHash())
                && properties.getEmbeddingModel().equals(existing.get().getModelName())) {
            return;
        }

        ProductEmbedding record = existing.orElseGet(() -> ProductEmbedding.builder()
                .productId(productId)
                .build());
        record.setContentHash(newHash);
        record.setModelName(properties.getEmbeddingModel());
        record.setStatus(EmbeddingStatus.PENDING);
        record.setRetryCount(0);
        record.setLastError(null);
        record.setUpdatedAt(OffsetDateTime.now());
        embeddingRepository.save(record);
    }

    /**
     * Discovers existing SELLING products lacking an embedding record and runs one sync batch.
     * Stops early if Gemini free-tier rate limits (HTTP 429) are hit.
     */
    public int syncPendingBatch() {
        if (!aiProviderClient.isAvailable()) {
            return 0;
        }
        int batchSize = Math.max(1, properties.getSyncBatchSize());
        List<UUID> missing = embeddingRepository.findSellingProductIdsMissingEmbedding(PageRequest.of(0, batchSize));
        for (UUID productId : missing) {
            enqueueIfContentChanged(productId);
        }

        List<ProductEmbedding> candidates = embeddingRepository.findSyncCandidates(
                EmbeddingStatus.PENDING, EmbeddingStatus.FAILED, MAX_RETRIES, PageRequest.of(0, batchSize));
        int synced = 0;
        for (ProductEmbedding candidate : candidates) {
            try {
                if (syncSingle(candidate.getProductId())) {
                    synced++;
                }
            } catch (AiProviderException e) {
                markFailed(candidate.getProductId(), e.getMessage());
                if (e.isRateLimited()) {
                    log.warn("Stopping embedding sync batch early due to AI rate limit (429)");
                    break;
                }
            } catch (RuntimeException e) {
                markFailed(candidate.getProductId(), e.getMessage());
                log.warn("Unexpected error syncing embedding for product {}: {}", candidate.getProductId(), e.getMessage());
            }
        }
        return synced;
    }

    public boolean syncSingle(UUID productId) {
        Optional<Product> found = productRepository.findById(productId);
        if (found.isEmpty()) {
            embeddingRepository.deleteById(productId);
            return false;
        }
        Product product = found.get();
        if (product.getStatus() != ProductStatus.SELLING) {
            if (embeddingRepository.existsById(productId)) {
                embeddingRepository.deleteById(productId);
            }
            return false;
        }
        String categoryName = categoryRepository.findById(product.getCategoryId())
                .map(Category::getCategoryName)
                .orElse("");
        String canonical = ProductContentHash.buildEmbeddingInput(
                product.getProductName(), categoryName, product.getDescription());
        String contentHash = ProductContentHash.sha256(canonical);

        float[] vector = aiProviderClient.embedText(canonical, EmbeddingTaskType.RETRIEVAL_DOCUMENT);
        vectorJdbcRepository.upsertReadyVector(productId, contentHash, properties.getEmbeddingModel(), vector);
        return true;
    }

    private void markFailed(UUID productId, String errorMessage) {
        embeddingRepository.findById(productId).ifPresent(record -> {
            record.setStatus(EmbeddingStatus.FAILED);
            record.setRetryCount(record.getRetryCount() + 1);
            record.setLastError(truncateError(errorMessage));
            record.setUpdatedAt(OffsetDateTime.now());
            embeddingRepository.save(record);
        });
    }

    private String truncateError(String msg) {
        if (msg == null) {
            return null;
        }
        return msg.length() > 500 ? msg.substring(0, 500) : msg;
    }
}
