package com.example.product_service.ai.job;

import com.example.product_service.ai.client.AiProviderClient;
import com.example.product_service.ai.service.ProductEmbeddingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically synchronizes pending product embeddings and backfills existing products.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductAiSyncJob {

    private final ProductEmbeddingService embeddingService;
    private final AiProviderClient aiProviderClient;

    @Scheduled(fixedDelayString = "${product.ai.sync-delay-ms:60000}", initialDelay = 15000)
    public void runSync() {
        if (!aiProviderClient.isAvailable()) {
            return;
        }
        int synced = embeddingService.syncPendingBatch();
        if (synced > 0) {
            log.info("Synchronized {} product embeddings", synced);
        }
    }
}
