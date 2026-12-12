package com.example.product_service.ai.service;

import com.example.product_service.ai.client.AiProviderClient;
import com.example.product_service.ai.client.AiProviderException;
import com.example.product_service.ai.config.AiProperties;
import com.example.product_service.ai.dto.AiSearchRequest;
import com.example.product_service.ai.dto.AiSearchResponse;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.common.response.ApiPageResponse;
import com.example.product_service.common.response.PageMetaResponse;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProductAiSearchServiceTests {

    @Mock ProductService productService;
    @Mock ProductRepository productRepository;
    @Mock CategoryRepository categoryRepository;
    @Mock ProductVectorJdbcRepository vectorJdbcRepository;
    @Mock PublicProductSupport publicProductSupport;
    @Mock AiProviderClient aiProviderClient;

    private ProductAiSearchService service;

    @BeforeEach
    void setUp() {
        AiProperties properties = new AiProperties();
        properties.setEnabled(true);
        properties.setMaxVectorDistance(0.55d);
        service = new ProductAiSearchService(
                productService,
                productRepository,
                categoryRepository,
                vectorJdbcRepository,
                publicProductSupport,
                aiProviderClient,
                properties
        );
    }

    @Test
    void rejectsInvalidPriceBounds() {
        AiSearchRequest request = AiSearchRequest.builder()
                .query("tai nghe")
                .minPriceVnd(500_000L)
                .maxPriceVnd(100_000L)
                .build();
        assertThrows(IllegalArgumentException.class, () -> service.aiSearch(request));
    }

    @Test
    void skipsLlmIntentParsingForShortSimpleQuery() {
        assertFalse(ProductAiSearchService.shouldParseIntent("tai nghe", new AiSearchRequest()));
        assertFalse(ProductAiSearchService.shouldParseIntent("tủ lạnh", new AiSearchRequest()));
        assertFalse(ProductAiSearchService.shouldParseIntent("đèn bàn", new AiSearchRequest()));
        assertTrue(ProductAiSearchService.shouldParseIntent("tai nghe duoi 1 trieu", new AiSearchRequest()));
        assertTrue(ProductAiSearchService.shouldParseIntent("tu 500k den 1 trieu", new AiSearchRequest()));
        assertTrue(ProductAiSearchService.shouldParseIntent("do tap gym cho nu", new AiSearchRequest()));
    }

    @Test
    void fallsBackToStandardSearchWhenAiUnavailableOrThrows() {
        UUID sellerId = UUID.randomUUID();
        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));
        when(aiProviderClient.isAvailable()).thenReturn(true);
        when(categoryRepository.findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE)).thenReturn(List.of());
        when(aiProviderClient.parseSearchIntent(anyString(), anyList()))
                .thenThrow(new AiProviderException("Timeout", false));

        ProductCardResponse card = ProductCardResponse.builder()
                .productId(UUID.randomUUID())
                .productName("Tai nghe chuẩn")
                .priceVnd(450_000L)
                .build();
        when(productService.searchPublicProducts(eq("tai nghe chong on duoi 1 trieu"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(ApiPageResponse.of(List.of(card), PageMetaResponse.of(1, 20, 1L, 1)));

        AiSearchResponse response = service.aiSearch(AiSearchRequest.builder()
                .query("tai nghe chong on duoi 1 trieu")
                .build());

        assertTrue(response.isFallbackUsed());
        assertEquals(1, response.getItems().size());
        assertEquals("Tai nghe chuẩn", response.getItems().getFirst().getProductName());
    }

    @Test
    void skipsDuplicateAllowedSellersLookupWhenAiDisabled() {
        when(aiProviderClient.isAvailable()).thenReturn(false);
        when(productService.searchPublicProducts(eq("ao thun"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(ApiPageResponse.of(List.of(), PageMetaResponse.of(1, 20, 0L, 0)));

        AiSearchResponse response = service.aiSearch(AiSearchRequest.builder().query("ao thun").build());
        assertTrue(response.isFallbackUsed());
        verify(publicProductSupport, never()).resolveAllowedSellers(any());
    }

    @Test
    void explicitFiltersOverrideAiParsedFiltersAndFuseByRrf() {
        UUID sellerId = UUID.randomUUID();
        UUID aiCategory = UUID.randomUUID();
        UUID explicitCategory = UUID.randomUUID();
        UUID pBoth = UUID.randomUUID();
        UUID pVectorOnly = UUID.randomUUID();

        when(publicProductSupport.resolveAllowedSellers(null)).thenReturn(List.of(sellerId));
        when(aiProviderClient.isAvailable()).thenReturn(true);
        when(categoryRepository.findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE)).thenReturn(List.of(
                Category.builder().categoryId(aiCategory).categoryName("AI Cat").status(CategoryStatus.VISIBLE).build(),
                Category.builder().categoryId(explicitCategory).categoryName("Explicit Cat").status(CategoryStatus.VISIBLE).build()
        ));
        when(aiProviderClient.parseSearchIntent(eq("tai nghe chong on duoi 1 trieu"), anyList()))
                .thenReturn(new ParsedSearchIntent("tai nghe chong on", aiCategory, 100_000L, 1_000_000L));

        Product prodBoth = Product.builder().productId(pBoth).productName("Tai nghe A").priceVnd(700_000L).status(ProductStatus.SELLING).build();
        Product prodVec = Product.builder().productId(pVectorOnly).productName("Headphone B").priceVnd(800_000L).status(ProductStatus.SELLING).build();

        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(prodBoth)));
        when(aiProviderClient.embedText("tai nghe chong on", EmbeddingTaskType.RETRIEVAL_QUERY))
                .thenReturn(new float[]{0.1f, 0.2f});
        when(vectorJdbcRepository.findNearestSellableProductIds(
                any(float[].class),
                eq(List.of(sellerId)),
                eq(explicitCategory),
                eq(100_000L),
                eq(500_000L),
                anyDouble(),
                anyInt()))
                .thenReturn(List.of(pVectorOnly, pBoth));

        when(publicProductSupport.loadOrderedProductCards(List.of(pBoth, pVectorOnly)))
                .thenReturn(List.of(
                        ProductCardResponse.builder().productId(pBoth).productName("Tai nghe A").build(),
                        ProductCardResponse.builder().productId(pVectorOnly).productName("Headphone B").build()
                ));

        AiSearchResponse response = service.aiSearch(AiSearchRequest.builder()
                .query("tai nghe chong on duoi 1 trieu")
                .categoryId(explicitCategory)
                .maxPriceVnd(500_000L)
                .build());

        assertFalse(response.isFallbackUsed());
        assertTrue(response.getAppliedFilters().isIntentParsedByAi());
        assertEquals(explicitCategory, response.getAppliedFilters().getCategoryId());
        assertEquals(100_000L, response.getAppliedFilters().getMinPriceVnd());
        assertEquals(500_000L, response.getAppliedFilters().getMaxPriceVnd());
        assertEquals(List.of(pBoth, pVectorOnly),
                response.getItems().stream().map(ProductCardResponse::getProductId).toList());
    }
}
