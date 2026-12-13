package com.example.product_service.search;

import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.notification.NotificationClient;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.media.common.MediaType;
import com.example.product_service.product.dto.model.MediaItem;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import org.junit.jupiter.api.Test;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "product.search.engine=opensearch",
        "product.search.fallback-to-postgres-on-error=false",
        "product.search.kafka.enabled=false",
        "product.internal.tokens.search-admin=search-reindex-secret",
        "product.inventory.provision.poll-ms=600000"
})
class ProductSearchReindexIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withInitScript("test-base-schema.sql");

    @Container
    static final OpenSearchContainer<?> OPENSEARCH = new OpenSearchContainer<>(
            DockerImageName.parse("opensearchproject/opensearch:2.19.1"));

    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("product.search.opensearch.uris", OPENSEARCH::getHttpHostAddress);
    }

    @Autowired MockMvc mvc;
    @Autowired ProductRepository productRepository;
    @Autowired CategoryRepository categoryRepository;

    @MockitoBean IdentityClientAdapter identityClientAdapter;
    @MockitoBean OrderInventoryClientAdapter orderInventoryClientAdapter;
    @MockitoBean NotificationClient notificationClient;

    @Test
    void internalReindexEnforcesTokenAndRebuildsAliasZeroDowntime() throws Exception {
        mvc.perform(post("/internal/v1/products/search/reindex"))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/internal/v1/products/search/reindex")
                        .header("X-Service-Token", "wrong-token"))
                .andExpect(status().isUnauthorized());

        UUID sellerId = UUID.randomUUID();
        Category category = categoryRepository.save(Category.builder()
                .categoryName("Gia dụng")
                .status(CategoryStatus.VISIBLE)
                .build());
        Product visibleProduct = productRepository.save(Product.builder()
                .sellerId(sellerId)
                .categoryId(category.getCategoryId())
                .productName("Nồi Cơm Điện Cao Tần")
                .priceVnd(2_200_000L)
                .status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("p/rice.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build());
        productRepository.save(Product.builder()
                .sellerId(sellerId)
                .categoryId(category.getCategoryId())
                .productName("Nồi Cơm Ẩn")
                .priceVnd(1_000_000L)
                .status(ProductStatus.HIDDEN)
                .build());

        when(identityClientAdapter.requireSellableMap(anyList())).thenReturn(Map.of(sellerId, true));
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(Map.of(sellerId, "Shop Gia Dụng"));
        when(orderInventoryClientAdapter.getCachedAvailabilityMap(anyList())).thenReturn(Map.of(visibleProduct.getProductId(), 5));

        mvc.perform(post("/internal/v1/products/search/reindex")
                        .header("X-Service-Token", "search-reindex-secret")
                        .param("zeroDowntime", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.indexedCount").value(2))
                .andExpect(jsonPath("$.data.aliasesSwapped").value(true));

        mvc.perform(get("/api/v1/products").param("q", "noi com dien"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].productId").value(visibleProduct.getProductId().toString()))
                .andExpect(jsonPath("$.data[0].sellerName").value("Shop Gia Dụng"))
                .andExpect(jsonPath("$.data[0].stockStatus").value("IN_STOCK"));
    }
}
