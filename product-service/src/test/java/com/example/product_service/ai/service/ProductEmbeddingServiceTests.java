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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProductEmbeddingServiceTests {

    @Mock ProductRepository productRepository;
    @Mock CategoryRepository categoryRepository;
    @Mock ProductEmbeddingRepository embeddingRepository;
    @Mock ProductVectorJdbcRepository vectorJdbcRepository;
    @Mock AiProviderClient aiProviderClient;

    private AiProperties properties;
    private ProductEmbeddingService service;

    @BeforeEach
    void setUp() {
        properties = new AiProperties();
        properties.setEnabled(true);
        properties.setEmbeddingModel("gemini-embedding-001");
        properties.setSyncBatchSize(10);
        service = new ProductEmbeddingService(
                productRepository,
                categoryRepository,
                embeddingRepository,
                vectorJdbcRepository,
                aiProviderClient,
                properties
        );
    }

    @Test
    void enqueueIfContentChangedSkipsWhenReadyAndHashUnchanged() {
        UUID productId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        Product product = Product.builder()
                .productId(productId)
                .categoryId(categoryId)
                .productName("Tai nghe Bluetooth")
                .description("Pin trau")
                .priceVnd(500_000L)
                .status(ProductStatus.SELLING)
                .build();
        when(productRepository.findById(productId)).thenReturn(Optional.of(product));
        when(categoryRepository.findById(categoryId)).thenReturn(Optional.of(
                Category.builder().categoryId(categoryId).categoryName("Điện tử").build()));

        String expectedHash = ProductContentHash.sha256(
                ProductContentHash.buildEmbeddingInput("Tai nghe Bluetooth", "Điện tử", "Pin trau"));
        when(embeddingRepository.findById(productId)).thenReturn(Optional.of(ProductEmbedding.builder()
                .productId(productId)
                .contentHash(expectedHash)
                .modelName("gemini-embedding-001")
                .status(EmbeddingStatus.READY)
                .build()));

        service.enqueueIfContentChanged(productId);
        verify(embeddingRepository, never()).save(any());
    }

    @Test
    void enqueueIfContentChangedMarksPendingWhenContentChanges() {
        UUID productId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        Product product = Product.builder()
                .productId(productId)
                .categoryId(categoryId)
                .productName("Tai nghe Bluetooth Pro")
                .description("Chống ồn chủ động")
                .priceVnd(900_000L)
                .status(ProductStatus.SELLING)
                .build();
        when(productRepository.findById(productId)).thenReturn(Optional.of(product));
        when(categoryRepository.findById(categoryId)).thenReturn(Optional.of(
                Category.builder().categoryId(categoryId).categoryName("Điện tử").build()));
        when(embeddingRepository.findById(productId)).thenReturn(Optional.of(ProductEmbedding.builder()
                .productId(productId)
                .contentHash("old-hash")
                .modelName("gemini-embedding-001")
                .status(EmbeddingStatus.READY)
                .build()));

        service.enqueueIfContentChanged(productId);
        verify(embeddingRepository).save(argThat(saved ->
                saved.getStatus() == EmbeddingStatus.PENDING
                        && saved.getRetryCount() == 0
                        && !saved.getContentHash().equals("old-hash")));
    }

    @Test
    void syncPendingBatchStopsEarlyOn429RateLimit() {
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID catId = UUID.randomUUID();

        when(aiProviderClient.isAvailable()).thenReturn(true);
        when(embeddingRepository.findSellingProductIdsMissingEmbedding(any(Pageable.class))).thenReturn(List.of());
        when(embeddingRepository.findSyncCandidates(eq(EmbeddingStatus.PENDING), eq(EmbeddingStatus.FAILED), eq(5), any(Pageable.class)))
                .thenReturn(List.of(
                        ProductEmbedding.builder().productId(p1).status(EmbeddingStatus.PENDING).build(),
                        ProductEmbedding.builder().productId(p2).status(EmbeddingStatus.PENDING).build()
                ));

        Product prod1 = Product.builder().productId(p1).categoryId(catId).productName("P1").description("D1").status(ProductStatus.SELLING).build();
        when(productRepository.findById(p1)).thenReturn(Optional.of(prod1));
        when(categoryRepository.findById(catId)).thenReturn(Optional.of(Category.builder().categoryId(catId).categoryName("C1").build()));
        when(aiProviderClient.embedText(anyString(), eq(EmbeddingTaskType.RETRIEVAL_DOCUMENT)))
                .thenThrow(new AiProviderException("HTTP 429", true));
        when(embeddingRepository.findById(p1)).thenReturn(Optional.of(
                ProductEmbedding.builder().productId(p1).status(EmbeddingStatus.PENDING).retryCount(0).build()));

        int synced = service.syncPendingBatch();
        assertEquals(0, synced);
        verify(embeddingRepository).save(argThat(rec ->
                rec.getProductId().equals(p1) && rec.getStatus() == EmbeddingStatus.FAILED && rec.getRetryCount() == 1));
        verify(productRepository, never()).findById(p2);
    }

    @Test
    void enqueueSkipsHiddenProductsAndDeletesRemovedEmbeddings() {
        UUID hiddenId = UUID.randomUUID();
        when(productRepository.findById(hiddenId)).thenReturn(Optional.of(
                Product.builder().productId(hiddenId).status(ProductStatus.HIDDEN).build()));
        service.enqueueIfContentChanged(hiddenId);
        verify(embeddingRepository, never()).save(any());
        verify(embeddingRepository, never()).deleteById(hiddenId);

        UUID removedId = UUID.randomUUID();
        when(productRepository.findById(removedId)).thenReturn(Optional.of(
                Product.builder().productId(removedId).status(ProductStatus.REMOVED).build()));
        when(embeddingRepository.existsById(removedId)).thenReturn(true);
        service.enqueueIfContentChanged(removedId);
        verify(embeddingRepository).deleteById(removedId);
        verify(embeddingRepository, never()).save(any());
    }
}
