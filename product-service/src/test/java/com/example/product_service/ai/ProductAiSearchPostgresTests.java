package com.example.product_service.ai;

import com.example.product_service.ai.client.AiProviderClient;
import com.example.product_service.ai.client.AiProviderException;
import com.example.product_service.ai.dto.CategoryOption;
import com.example.product_service.ai.dto.EmbeddingTaskType;
import com.example.product_service.ai.dto.ParsedSearchIntent;
import com.example.product_service.ai.repository.ProductVectorJdbcRepository;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.product.dto.SellerPublicDto;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies Flyway V1..V7 on pgvector/pgvector:pg16, cosine distance queries, G-06 enforcement, and AI fallback.
 */
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "product.ai.enabled=true",
        "product.ai.api-key=test-key"
})
@AutoConfigureMockMvc
@Import(PgvectorTestcontainersConfiguration.class)
class ProductAiSearchPostgresTests {

    private static final UUID CAT_ELECTRONICS = UUID.fromString("c3333333-3333-3333-3333-333333333333");

    @Autowired MockMvc mvc;
    @Autowired ProductRepository productRepository;
    @Autowired ProductVectorJdbcRepository vectorJdbcRepository;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean IdentityClientAdapter identityClientAdapter;
    @MockitoBean OrderInventoryClientAdapter orderInventoryClientAdapter;
    @MockitoBean AiProviderClient aiProviderClient;

    private UUID sellableSeller;
    private UUID bannedSeller;
    private Product sellingHeadphone;
    private Product sellingExpensiveLaptop;
    private Product hiddenHeadphone;
    private Product bannedSellerHeadphone;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM product_embeddings");
        jdbc.update("DELETE FROM products");

        sellableSeller = UUID.randomUUID();
        bannedSeller = UUID.randomUUID();

        sellingHeadphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellableSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe Bluetooth Sony WH")
                .description("Chống ồn chủ động dùng đi làm văn phòng")
                .priceVnd(850_000L)
                .status(ProductStatus.SELLING)
                .build());

        sellingExpensiveLaptop = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellableSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Laptop Gaming 16 inch")
                .description("Máy tính cấu hình cao")
                .priceVnd(25_000_000L)
                .status(ProductStatus.SELLING)
                .build());

        hiddenHeadphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellableSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe ẩn")
                .description("Chống ồn")
                .priceVnd(500_000L)
                .status(ProductStatus.HIDDEN)
                .build());

        bannedSellerHeadphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(bannedSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe shop bị cấm")
                .description("Chống ồn")
                .priceVnd(500_000L)
                .status(ProductStatus.SELLING)
                .build());

        float[] headphoneVec = basisVector(768, 0, 1.0f);
        float[] laptopVec = basisVector(768, 1, 1.0f);

        vectorJdbcRepository.upsertReadyVector(sellingHeadphone.getProductId(), "h1", "gemini-embedding-001", headphoneVec);
        vectorJdbcRepository.upsertReadyVector(sellingExpensiveLaptop.getProductId(), "h2", "gemini-embedding-001", laptopVec);
        vectorJdbcRepository.upsertReadyVector(hiddenHeadphone.getProductId(), "h3", "gemini-embedding-001", headphoneVec);
        vectorJdbcRepository.upsertReadyVector(bannedSellerHeadphone.getProductId(), "h4", "gemini-embedding-001", headphoneVec);

        when(identityClientAdapter.isSellerSellable(any())).thenAnswer(inv -> sellableSeller.equals(inv.getArgument(0)));
        when(identityClientAdapter.getSellableMap(anyList())).thenAnswer(inv -> {
            List<UUID> ids = inv.getArgument(0);
            Map<UUID, Boolean> map = new java.util.HashMap<>();
            for (UUID id : ids) {
                map.put(id, id.equals(sellableSeller));
            }
            return map;
        });
        when(identityClientAdapter.getSellerPublic(sellableSeller)).thenReturn(
                SellerPublicDto.builder().sellerId(sellableSeller).sellerName("Audio Official").build());
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(
                Map.of(sellableSeller, "Audio Official"));
        when(orderInventoryClientAdapter.getAvailabilityMap(anyList())).thenReturn(
                Map.of(sellingHeadphone.getProductId(), 12, sellingExpensiveLaptop.getProductId(), 3));
    }

    @Test
    void pgvectorQueryEnforcesG06AndPriceFilterAndAiSearchEndpointWorksEndToEnd() throws Exception {
        float[] queryVec = basisVector(768, 0, 1.0f);

        // Direct pgvector verification: must exclude HIDDEN and bannedSeller products.
        List<UUID> directMatches = vectorJdbcRepository.findNearestSellableProductIds(
                queryVec,
                List.of(sellableSeller),
                CAT_ELECTRONICS,
                null,
                1_000_000L,
                0.55d,
                10);
        assertEquals(List.of(sellingHeadphone.getProductId()), directMatches);

        when(aiProviderClient.isAvailable()).thenReturn(true);
        when(aiProviderClient.parseSearchIntent(eq("do nghe nhac di lam duoi 1 trieu"), anyList()))
                .thenReturn(new ParsedSearchIntent("thiet bi am thanh di lam", CAT_ELECTRONICS, null, 1_000_000L));
        when(aiProviderClient.embedText("thiet bi am thanh di lam", EmbeddingTaskType.RETRIEVAL_QUERY))
                .thenReturn(queryVec);

        // Notice query does not contain literal product name "Sony", yet pgvector finds it!
        mvc.perform(post("/api/v1/products/ai-search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query": "do nghe nhac di lam duoi 1 trieu"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fallbackUsed").value(false))
                .andExpect(jsonPath("$.data.appliedFilters.categoryId").value(CAT_ELECTRONICS.toString()))
                .andExpect(jsonPath("$.data.appliedFilters.maxPriceVnd").value(1000000))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].productId").value(sellingHeadphone.getProductId().toString()))
                .andExpect(jsonPath("$.data.items[0].stockStatus").value("IN_STOCK"));

        // Enforce maxLength = 100 matching frontend search inputs.
        mvc.perform(post("/api/v1/products/ai-search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + "a".repeat(101) + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aiSearchFallsBackToStandardP37SearchOnGemini429() throws Exception {
        when(aiProviderClient.isAvailable()).thenReturn(true);
        when(aiProviderClient.parseSearchIntent(anyString(), anyList()))
                .thenThrow(new AiProviderException("HTTP 429", true));

        mvc.perform(post("/api/v1/products/ai-search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query": "tai nghe bluetooth"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fallbackUsed").value(true))
                .andExpect(jsonPath("$.data.items", hasSize(1)))
                .andExpect(jsonPath("$.data.items[0].productId").value(sellingHeadphone.getProductId().toString()));
    }

    @Test
    void relatedAndAlternativesUsePgvectorAndEnforceInStockAndG06() throws Exception {
        // Add an IN_STOCK close headphone from another sellable seller and an OUT_OF_STOCK even closer headphone.
        UUID secondSellableSeller = UUID.randomUUID();
        Product outOfStockCloserHeadphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(secondSellableSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe hết hàng gần hơn")
                .description("Chống ồn")
                .priceVnd(840_000L)
                .status(ProductStatus.SELLING)
                .build());
        Product inStockAlternativeHeadphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(secondSellableSeller)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe thay thế còn hàng")
                .description("Chống ồn văn phòng")
                .priceVnd(900_000L)
                .status(ProductStatus.SELLING)
                .build());

        // Vectors normalized: [1, 0, ...] for source, [0.99, 0.14, ...] for out-of-stock, [0.95, 0.31, ...] for in-stock alt
        vectorJdbcRepository.upsertReadyVector(outOfStockCloserHeadphone.getProductId(), "h5", "gemini-embedding-001",
                twoDimBasis(768, 0.99f, 0.141f));
        vectorJdbcRepository.upsertReadyVector(inStockAlternativeHeadphone.getProductId(), "h6", "gemini-embedding-001",
                twoDimBasis(768, 0.95f, 0.312f));

        when(identityClientAdapter.isSellerSellable(any())).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            return id.equals(sellableSeller) || id.equals(secondSellableSeller);
        });
        when(identityClientAdapter.getSellableMap(anyList())).thenAnswer(inv -> {
            List<UUID> ids = inv.getArgument(0);
            Map<UUID, Boolean> map = new java.util.HashMap<>();
            for (UUID id : ids) {
                map.put(id, id.equals(sellableSeller) || id.equals(secondSellableSeller));
            }
            return map;
        });
        when(identityClientAdapter.getSellerPublic(secondSellableSeller)).thenReturn(
                SellerPublicDto.builder().sellerId(secondSellableSeller).sellerName("Partner Shop").build());
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(
                Map.of(sellableSeller, "Audio Official", secondSellableSeller, "Partner Shop"));
        when(orderInventoryClientAdapter.getAvailabilityMap(anyList())).thenReturn(Map.of(
                sellingHeadphone.getProductId(), 0,
                outOfStockCloserHeadphone.getProductId(), 0,
                inStockAlternativeHeadphone.getProductId(), 7,
                sellingExpensiveLaptop.getProductId(), 3
        ));

        // /related puts IN_STOCK products first and excludes HIDDEN / bannedSeller.
        mvc.perform(get("/api/v1/products/{id}/related", sellingHeadphone.getProductId())
                        .param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(3)))
                .andExpect(jsonPath("$.data[0].productId").value(inStockAlternativeHeadphone.getProductId().toString()))
                .andExpect(jsonPath("$.data[0].stockStatus").value("IN_STOCK"));

        // /alternatives strictly excludes OUT_OF_STOCK even when closer in vector space, and prioritizes +/-30% price band.
        mvc.perform(get("/api/v1/products/{id}/alternatives", sellingHeadphone.getProductId())
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].productId").value(inStockAlternativeHeadphone.getProductId().toString()))
                .andExpect(jsonPath("$.data[0].stockStatus").value("IN_STOCK"))
                .andExpect(jsonPath("$.data[1].productId").value(sellingExpensiveLaptop.getProductId().toString()))
                .andExpect(jsonPath("$.data[1].stockStatus").value("IN_STOCK"));

        // Source products that violate G-06 (HIDDEN or non-sellable seller) must reject with 404.
        mvc.perform(get("/api/v1/products/{id}/related", hiddenHeadphone.getProductId())).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/products/{id}/alternatives", hiddenHeadphone.getProductId())).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/products/{id}/related", bannedSellerHeadphone.getProductId())).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/products/{id}/alternatives", bannedSellerHeadphone.getProductId())).andExpect(status().isNotFound());
    }

    private static float[] twoDimBasis(int dims, float v0, float v1) {
        float[] v = new float[dims];
        v[0] = v0;
        v[1] = v1;
        return v;
    }

    private static float[] basisVector(int dims, int index, float value) {
        float[] v = new float[dims];
        v[index] = value;
        return v;
    }
}
