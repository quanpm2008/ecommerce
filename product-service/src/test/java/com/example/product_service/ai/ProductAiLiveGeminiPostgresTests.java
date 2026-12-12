package com.example.product_service.ai;

import com.example.product_service.ai.service.ProductEmbeddingService;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.product.dto.SellerPublicDto;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Live end-to-end smoke test calling real Gemini API ({@code gemini-3.5-flash-lite} + {@code gemini-embedding-001})
 * and real PostgreSQL pgvector when {@code GEMINI_API_KEY} is present in the environment.
 */
@EnabledIfEnvironmentVariable(named = "GEMINI_API_KEY", matches = ".+")
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "product.ai.enabled=true"
})
@AutoConfigureMockMvc
@Import(PgvectorTestcontainersConfiguration.class)
class ProductAiLiveGeminiPostgresTests {

    private static final UUID CAT_FASHION = UUID.fromString("c1111111-1111-1111-1111-111111111111");
    private static final UUID CAT_ELECTRONICS = UUID.fromString("c3333333-3333-3333-3333-333333333333");
    private static final UUID CAT_SPORTS = UUID.fromString("c7777777-1111-1111-1111-111111111111");

    @Autowired MockMvc mvc;
    @Autowired ProductRepository productRepository;
    @Autowired ProductEmbeddingService embeddingService;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean IdentityClientAdapter identityClientAdapter;
    @MockitoBean OrderInventoryClientAdapter orderInventoryClientAdapter;

    private UUID sellerId;
    private Product headphone;
    private Product wiredEarphone;
    private Product yogaMat;
    private Product jacket;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM product_embeddings");
        jdbc.update("DELETE FROM products");

        sellerId = UUID.randomUUID();

        headphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellerId)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe chụp tai chống ồn chủ động ANC Pro")
                .description("Âm thanh Hi-Res, cách âm tốt cho dân văn phòng và học tập, pin 40 giờ")
                .priceVnd(890_000L)
                .status(ProductStatus.SELLING)
                .build());

        wiredEarphone = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellerId)
                .categoryId(CAT_ELECTRONICS)
                .productName("Tai nghe nhét tai chống ồn Studio Mini")
                .description("Tai nghe gọn nhẹ đeo đi làm, micro đàm thoại rõ")
                .priceVnd(790_000L)
                .status(ProductStatus.SELLING)
                .build());

        yogaMat = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellerId)
                .categoryId(CAT_SPORTS)
                .productName("Thảm tập Yoga TPE 8mm chống trượt")
                .description("Đồ tập thể dục tại nhà cho nữ, êm ái bám sàn tốt")
                .priceVnd(250_000L)
                .status(ProductStatus.SELLING)
                .build());

        jacket = productRepository.saveAndFlush(Product.builder()
                .sellerId(sellerId)
                .categoryId(CAT_FASHION)
                .productName("Áo khoác gió nam chống nước")
                .description("Mặc đi làm hoặc đi phượt mùa mưa")
                .priceVnd(420_000L)
                .status(ProductStatus.SELLING)
                .build());

        when(identityClientAdapter.isSellerSellable(sellerId)).thenReturn(true);
        when(identityClientAdapter.getSellableMap(anyList())).thenReturn(Map.of(sellerId, true));
        when(identityClientAdapter.getSellerPublic(sellerId)).thenReturn(
                SellerPublicDto.builder().sellerId(sellerId).sellerName("Demo Mall").build());
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(
                Map.of(sellerId, "Demo Mall"));
        when(orderInventoryClientAdapter.getAvailabilityMap(anyList())).thenReturn(Map.of(
                headphone.getProductId(), 0,
                wiredEarphone.getProductId(), 12,
                yogaMat.getProductId(), 15,
                jacket.getProductId(), 8
        ));
    }

    @Test
    void embedsRealCatalogAndRetrievesVietnameseSemanticQueryViaLiveGemini() throws Exception {
        int synced = embeddingService.syncPendingBatch();
        assertEquals(4, synced);

        mvc.perform(post("/api/v1/products/ai-search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query": "đồ nghe nhạc cách âm cho dân văn phòng dưới 1 triệu"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fallbackUsed").value(false))
                .andExpect(jsonPath("$.data.appliedFilters.intentParsedByAi").value(true))
                .andExpect(jsonPath("$.data.appliedFilters.maxPriceVnd").value(1000000))
                .andExpect(jsonPath("$.data.items", hasSize(greaterThanOrEqualTo(1))));

        // /related and /alternatives work on stored Gemini embeddings (no extra LLM calls).
        mvc.perform(get("/api/v1/products/{id}/related", headphone.getProductId()).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].productId").value(wiredEarphone.getProductId().toString()));

        mvc.perform(get("/api/v1/products/{id}/alternatives", headphone.getProductId()).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].productId").value(wiredEarphone.getProductId().toString()))
                .andExpect(jsonPath("$.data[0].stockStatus").value("IN_STOCK"));
    }
}
