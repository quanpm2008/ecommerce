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
import com.example.product_service.product.service.ProductService;
import com.example.product_service.search.service.ProductSearchIndexer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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

import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "product.search.engine=opensearch",
        "product.search.fallback-to-postgres-on-error=false",
        "product.search.kafka.enabled=true",
        "product.search.kafka.product-topic=ecommerce.test.os.product.unused2.v1",
        "product.search.kafka.product-group=product-service-os-unused2-it",
        "product.search.kafka.identity-topic=ecommerce.test.os.identity.events.v1",
        "product.search.kafka.identity-group=product-service-os-identity-sync-it",
        "product.search.outbox.poll-ms=600000",
        "product.inventory.provision.poll-ms=600000"
})
class IdentitySellerEventSyncIT {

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

    @Autowired ProductService productService;
    @Autowired ProductRepository productRepository;
    @Autowired CategoryRepository categoryRepository;
    @Autowired ProductSearchIndexer indexer;

    @MockitoBean IdentityClientAdapter identityClientAdapter;
    @MockitoBean OrderInventoryClientAdapter orderInventoryClientAdapter;
    @MockitoBean NotificationClient notificationClient;

    @Test
    void identityBanAndUnbanEventsToggleSellerSellabilityInOpenSearch() throws Exception {
        UUID sellerId = UUID.randomUUID();
        Category category = categoryRepository.save(Category.builder()
                .categoryName("Điện tử")
                .status(CategoryStatus.VISIBLE)
                .build());
        Product product = productRepository.save(Product.builder()
                .sellerId(sellerId)
                .categoryId(category.getCategoryId())
                .productName("Loa Bluetooth Mini")
                .priceVnd(450_000L)
                .status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("p/spk.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build());

        when(identityClientAdapter.requireSellableMap(anyList())).thenReturn(Map.of(sellerId, true));
        when(identityClientAdapter.getSellerNames(anyList())).thenReturn(Map.of(sellerId, "Shop Loa"));
        when(orderInventoryClientAdapter.getCachedAvailabilityMap(anyList())).thenReturn(Map.of(product.getProductId(), 10));

        indexer.indexProduct(product.getProductId(), 1L);
        awaitSearchTotal("loa bluetooth", 1L);

        try (var producer = new KafkaProducer<String, String>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {

            when(identityClientAdapter.requireCurrentSellability(sellerId)).thenReturn(false);
            producer.send(new ProducerRecord<>(
                    "ecommerce.test.os.identity.events.v1",
                    sellerId.toString(),
                    "{\"eventType\":\"seller.banned\",\"aggregateId\":\"" + sellerId + "\"}")).get();
            awaitSearchTotal("loa bluetooth", 0L);

            when(identityClientAdapter.requireCurrentSellability(sellerId)).thenReturn(true);
            producer.send(new ProducerRecord<>(
                    "ecommerce.test.os.identity.events.v1",
                    sellerId.toString(),
                    "{\"eventType\":\"seller.unbanned\",\"aggregateId\":\"" + sellerId + "\"}")).get();
            awaitSearchTotal("loa bluetooth", 1L);
        }
    }

    private void awaitSearchTotal(String q, long expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(25));
        while (Instant.now().isBefore(deadline)) {
            long total = productService.searchPublicProducts(q, null, null, null, null, PageRequest.of(0, 10))
                    .getMeta().getTotalItems();
            if (total == expected) {
                return;
            }
            Thread.sleep(250);
        }
        fail("Timed out waiting for OpenSearch total=" + expected + " for query=" + q);
    }
}
