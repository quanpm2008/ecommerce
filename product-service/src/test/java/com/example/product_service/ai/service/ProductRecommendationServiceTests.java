package com.example.product_service.ai.service;

import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.service.ProductService;
import com.example.product_service.product.service.PublicProductSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProductRecommendationServiceTests {

    @Mock ProductService productService;
    @Mock ProductRepository productRepository;
    @Mock ProductVectorJdbcRepository vectorJdbcRepository;
    @Mock PublicProductSupport publicProductSupport;

    private AiProperties aiProperties;
    private ProductRecommendationService service;

    @BeforeEach
    void setUp() {
        aiProperties = new AiProperties();
        aiProperties.setEnabled(true);
        service = new ProductRecommendationService(
                productService,
                productRepository,
                vectorJdbcRepository,
                publicProductSupport,
                aiProperties
        );
    }

    @Test
    void relatedThrowsWhenProductMissing() {
        UUID missingId = UUID.randomUUID();
        when(publicProductSupport.requireSellablePublicProduct(missingId))
                .thenThrow(new ProductNotFoundException("Missing"));
        assertThrows(ProductNotFoundException.class, () -> service.getRelatedProducts(missingId, 8));
    }

    @Test
    void relatedPrioritizesInStockWhileUsingVectorSimilarity() {
        UUID sourceId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID outId = UUID.randomUUID();
        UUID in1Id = UUID.randomUUID();
        UUID in2Id = UUID.randomUUID();

        when(publicProductSupport.requireSellablePublicProduct(sourceId)).thenReturn(
                Product.builder().productId(sourceId).priceVnd(500_000L).status(ProductStatus.SELLING).build());
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));
        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), isNull(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(outId, in1Id, in2Id));
        when(publicProductSupport.loadOrderedProductCards(List.of(outId, in1Id, in2Id)))
                .thenReturn(List.of(
                        ProductCardResponse.builder().productId(outId).stockStatus("OUT_OF_STOCK").build(),
                        ProductCardResponse.builder().productId(in1Id).stockStatus("IN_STOCK").build(),
                        ProductCardResponse.builder().productId(in2Id).stockStatus("IN_STOCK").build()
                ));

        List<ProductCardResponse> result = service.getRelatedProducts(sourceId, 3);
        assertEquals(List.of(in1Id, in2Id, outId),
                result.stream().map(ProductCardResponse::getProductId).toList());
        verify(productService, never()).getRelatedProducts(any(), any());
    }

    @Test
    void relatedFallsBackToCategoryWhenNoVectorNeighborsExist() {
        UUID sourceId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID catMatchId = UUID.randomUUID();

        when(publicProductSupport.requireSellablePublicProduct(sourceId)).thenReturn(
                Product.builder().productId(sourceId).priceVnd(500_000L).status(ProductStatus.SELLING).build());
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));
        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), isNull(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of());
        when(productService.getRelatedProducts(sourceId, 8)).thenReturn(List.of(
                ProductCardResponse.builder().productId(catMatchId).productName("Same Cat").build()));

        List<ProductCardResponse> result = service.getRelatedProducts(sourceId, 8);
        assertEquals(1, result.size());
        assertEquals(catMatchId, result.getFirst().getProductId());
    }

    @Test
    void alternativesFilterStrictlyInStockAndWidenPriceBandIfNeeded() {
        UUID sourceId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID outInBandId = UUID.randomUUID();
        UUID inBandId = UUID.randomUUID();
        UUID wideInStockId = UUID.randomUUID();

        when(publicProductSupport.requireSellablePublicProduct(sourceId)).thenReturn(
                Product.builder().productId(sourceId).priceVnd(1_000_000L).status(ProductStatus.SELLING).build());
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));

        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), eq(700_000L), eq(1_300_000L), isNull(), anyInt()))
                .thenReturn(List.of(outInBandId, inBandId));
        when(publicProductSupport.loadOrderedProductCards(List.of(outInBandId, inBandId)))
                .thenReturn(List.of(
                        ProductCardResponse.builder().productId(outInBandId).stockStatus("OUT_OF_STOCK").build(),
                        ProductCardResponse.builder().productId(inBandId).stockStatus("IN_STOCK").build()
                ));

        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), isNull(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(outInBandId, inBandId, wideInStockId));
        when(publicProductSupport.loadOrderedProductCards(List.of(outInBandId, inBandId, wideInStockId)))
                .thenReturn(List.of(
                        ProductCardResponse.builder().productId(outInBandId).stockStatus("OUT_OF_STOCK").build(),
                        ProductCardResponse.builder().productId(inBandId).stockStatus("IN_STOCK").build(),
                        ProductCardResponse.builder().productId(wideInStockId).stockStatus("IN_STOCK").build()
                ));

        List<ProductCardResponse> result = service.getAlternativeProducts(sourceId, 2);
        assertEquals(List.of(inBandId, wideInStockId),
                result.stream().map(ProductCardResponse::getProductId).toList());
        assertTrue(result.stream().allMatch(c -> "IN_STOCK".equals(c.getStockStatus())));
    }

    @Test
    void alternativesFallBackToCategoryInStockWhenAiDisabled() {
        aiProperties.setEnabled(false);
        UUID sourceId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID inCatId = UUID.randomUUID();
        UUID outCatId = UUID.randomUUID();

        when(publicProductSupport.requireSellablePublicProduct(sourceId)).thenReturn(
                Product.builder().productId(sourceId).categoryId(categoryId).priceVnd(500_000L).status(ProductStatus.SELLING).build());
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));

        Product pIn = Product.builder().productId(inCatId).categoryId(categoryId).priceVnd(520_000L).status(ProductStatus.SELLING).build();
        Product pOut = Product.builder().productId(outCatId).categoryId(categoryId).priceVnd(480_000L).status(ProductStatus.SELLING).build();
        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(pOut, pIn)));
        when(publicProductSupport.toProductCardResponses(anyList())).thenReturn(List.of(
                ProductCardResponse.builder().productId(outCatId).stockStatus("OUT_OF_STOCK").build(),
                ProductCardResponse.builder().productId(inCatId).stockStatus("IN_STOCK").build()
        ));

        List<ProductCardResponse> result = service.getAlternativeProducts(sourceId, 1);
        assertEquals(List.of(inCatId), result.stream().map(ProductCardResponse::getProductId).toList());
    }

    @Test
    void alternativesBackfillFromCategoryWhenVectorReturnsFewerThanLimit() {
        UUID sourceId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID vecInId = UUID.randomUUID();
        UUID catInId = UUID.randomUUID();

        when(publicProductSupport.requireSellablePublicProduct(sourceId)).thenReturn(
                Product.builder().productId(sourceId).categoryId(categoryId).priceVnd(500_000L).status(ProductStatus.SELLING).build());
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));

        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), anyLong(), anyLong(), isNull(), anyInt()))
                .thenReturn(List.of(vecInId));
        when(vectorJdbcRepository.findNearestNeighborsForProduct(
                eq(sourceId), eq(List.of(sellerId)), isNull(), isNull(), isNull(), isNull(), anyInt()))
                .thenReturn(List.of(vecInId));
        when(publicProductSupport.loadOrderedProductCards(List.of(vecInId)))
                .thenReturn(List.of(ProductCardResponse.builder().productId(vecInId).stockStatus("IN_STOCK").build()));

        Product pVec = Product.builder().productId(vecInId).categoryId(categoryId).priceVnd(520_000L).status(ProductStatus.SELLING).build();
        Product pCat = Product.builder().productId(catInId).categoryId(categoryId).priceVnd(550_000L).status(ProductStatus.SELLING).build();
        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(pVec, pCat)));
        when(publicProductSupport.toProductCardResponses(anyList())).thenReturn(List.of(
                ProductCardResponse.builder().productId(vecInId).stockStatus("IN_STOCK").build(),
                ProductCardResponse.builder().productId(catInId).stockStatus("IN_STOCK").build()
        ));

        List<ProductCardResponse> result = service.getAlternativeProducts(sourceId, 2);
        assertEquals(List.of(vecInId, catInId), result.stream().map(ProductCardResponse::getProductId).toList());
    }
}
