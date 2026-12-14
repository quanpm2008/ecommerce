package com.example.product_service.search;

import com.example.product_service.category.dto.UpdateCategoryRequest;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.category.service.CategoryService;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.notification.NotificationClient;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.client.order.dto.InventoryDetailDto;
import com.example.product_service.client.order.dto.ReviewEligibilityDto;
import com.example.product_service.product.dto.model.MediaItem;
import com.example.product_service.product.dto.request.RemoveProductRequest;
import com.example.product_service.product.dto.request.UpdateProductRequest;
import com.example.product_service.product.dto.request.UpdateProductStatusRequest;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.service.ProductService;
import com.example.product_service.review.dto.CreateReviewRequest;
import com.example.product_service.review.service.ReviewService;
import com.example.product_service.search.messaging.ProductSearchOutboxRelay;
import com.example.product_service.search.service.ProductSearchIndexer;
import org.junit.jupiter.api.Test;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "product.search.engine=opensearch",
        "product.search.fallback-to-postgres-on-error=false",
        "product.search.kafka.enabled=true",
        "product.search.kafka.product-topic=ecommerce.test.os.product.events.v1",
        "product.search.kafka.product-group=product-service-os-sync-it",
        "product.search.kafka.identity-topic=ecommerce.test.os.identity.unused.v1",
        "product.search.kafka.identity-group=product-service-os-unused-it",
        "product.search.outbox.poll-ms=600000",
        "product.inventory.provision.poll-ms=600000"
})
class ProductSearchOutboxKafkaIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withInitScript("test-base-schema.sql");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.4.0"));

    @Container
    static final OpenSearchContainer<?> OPENSEARCH = new OpenSearchContainer<>(
            DockerImageName.parse("opensearchproject/opensearch:2.19.1"));

    @DynamicPropertySource
    static void configureContainers(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("product.search.opensearch.uris", OPENSEARCH::getHttpHostAddress);
        registry.add("product.search.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired MockMvc mvc;
    @Autowired ProductService productService;
    @Autowired CategoryService categoryService;
    @Autowired ReviewService reviewService;
    @Autowired ProductRepository productRepository;
    @Autowired CategoryRepository categoryRepository;
    @Autowired JdbcClient jdbc;
    @Autowired ProductSearchOutboxRelay relay;
    @Autowired ProductSearchIndexer indexer;

    @MockitoBean IdentityClientAdapter identityClientAdapter;
    @MockitoBean OrderInventoryClientAdapter orderInventoryClientAdapter;
    @MockitoBean NotificationClient notificationClient;

    @Test
    void outboxKafkaSyncCoversMutationsReviewsCategoryAdminAndRejectsLegacyAiSearchEndpoint() throws Exception {
        // Legacy /ai-search endpoint must no longer exist
        mvc.perform(post("/api/v1/products/ai-search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"ao\"}"))
                .andExpect(status().is4xxClientError());

        UUID sellerId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        Category category = categoryRepository.save(Category.builder()
                .categoryName("Thời trang Nam")
                .status(CategoryStatus.VISIBLE)
                .build());
        Product saved = productRepository.save(Product.builder()
                .sellerId(sellerId)
                .categoryId(category.getCategoryId())
                .productName("Áo Khoác Gió")
                .description("Chống nước nhẹ")
                .priceVnd(350_000L)
                .status(ProductStatus.HIDDEN)
                .media(List.of(MediaItem.builder()
                        .objectKey("p/jacket.jpg")
                        .mediaType(com.example.product_service.media.common.MediaType.IMAGE)
                        .sortOrder(1)
                        .isCover(true)
                        .build()))
                .build());

        when(identityClientAdapter.requireSellableMap(anyList())).thenReturn(Map.of(sellerId, true));
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(Map.of(sellerId, "Shop Phong Cách"));
        when(orderInventoryClientAdapter.getDetailMap(anyList()))
                .thenReturn(Map.of(saved.getProductId(), InventoryDetailDto.builder()
                        .productId(saved.getProductId()).onHandQuantity(20).reservedQuantity(0).availableQuantity(20).build()));
        when(orderInventoryClientAdapter.getCachedAvailabilityMap(anyList()))
                .thenReturn(Map.of(saved.getProductId(), 20));
        when(orderInventoryClientAdapter.checkReviewEligibility(any(), any()))
                .thenReturn(ReviewEligibilityDto.builder().eligible(true).productId(saved.getProductId()).build());

        // Publish product HIDDEN -> SELLING
        productService.updateProductStatus(sellerId, saved.getProductId(), new UpdateProductStatusRequest(ProductStatus.SELLING));
        relayAndAwaitCount("ao khoac", 1L);

        // Rename product via updateProduct
        UpdateProductRequest rename = UpdateProductRequest.builder()
                .productName("Áo Hoodie Nỉ")
                .categoryId(category.getCategoryId())
                .priceVnd(420_000L)
                .description("Ấm áp")
                .media(saved.getMedia())
                .build();
        productService.updateProduct(sellerId, saved.getProductId(), rename);
        relayAndAwaitCount("hoodie", 1L);

        // Create review -> updates ratingAverage in OpenSearch
        CreateReviewRequest reviewReq = CreateReviewRequest.builder()
                .orderItemId(UUID.randomUUID())
                .rating(5)
                .content("Rất đẹp")
                .build();
        reviewService.createReview(customerId, saved.getProductId(), reviewReq);
        awaitCondition(() -> {
            relay.relayOnce();
            var cards = productService.searchPublicProducts("hoodie", null, null, null, null, PageRequest.of(0, 10)).getData();
            return !cards.isEmpty() && Double.valueOf(5.0).equals(cards.getFirst().getRatingAverage());
        });

        // Update category name -> re-indexes category products
        categoryService.updateCategory(adminId, category.getCategoryId().toString(),
                UpdateCategoryRequest.builder().categoryName("Áo Mùa Đông").build());
        relay.relayOnce();
        awaitCondition(() -> {
            var remaining = jdbc.sql("select count(*) from product_search_outbox where published_at is null")
                    .query(Long.class).single();
            return remaining == 0L;
        });

        // External version monotonicity: stale version <= outbox max must not revert newer state
        indexer.indexProduct(saved.getProductId(), 1L);

        // Admin remove -> disappears from public OpenSearch
        productService.removeProductByAdmin(adminId, saved.getProductId(), new RemoveProductRequest("Vi phạm"));
        relayAndAwaitCount("hoodie", 0L);

        // Admin restore -> HIDDEN (still not visible until seller enables SELLING)
        productService.restoreProductByAdmin(adminId, saved.getProductId());
        productService.updateProductStatus(sellerId, saved.getProductId(), new UpdateProductStatusRequest(ProductStatus.SELLING));
        relayAndAwaitCount("hoodie", 1L);
    }

    private void relayAndAwaitCount(String q, long expectedTotal) throws InterruptedException {
        awaitCondition(() -> {
            relay.relayOnce();
            long total = productService.searchPublicProducts(q, null, null, null, null, PageRequest.of(0, 10))
                    .getMeta().getTotalItems();
            return total == expectedTotal;
        });
    }

    private static void awaitCondition(Check check) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(25));
        while (Instant.now().isBefore(deadline)) {
            if (check.evaluate()) {
                return;
            }
            Thread.sleep(250);
        }
        fail("Timed out waiting for OpenSearch Kafka sync condition");
    }

    @FunctionalInterface
    private interface Check {
        boolean evaluate();
    }
}
