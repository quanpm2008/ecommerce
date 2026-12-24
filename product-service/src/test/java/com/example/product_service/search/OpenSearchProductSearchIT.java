package com.example.product_service.search;

import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.media.service.S3MediaStorage;
import com.example.product_service.product.dto.response.ProductCardResponse;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.service.PublicProductSupport;
import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchCriteria;
import com.example.product_service.search.dto.ProductSearchDocument;
import com.example.product_service.search.service.OpenSearchProductSearchGateway;
import com.example.product_service.search.service.PostgresProductSearchGateway;
import com.example.product_service.search.service.ProductSearchIndexManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.Refresh;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class OpenSearchProductSearchIT {

    @Container
    static final OpenSearchContainer<?> OPENSEARCH = new OpenSearchContainer<>(
            DockerImageName.parse("opensearchproject/opensearch:2.19.1"));

    private static OpenSearchTransport transport;
    private static OpenSearchClient client;
    private static ProductOpenSearchProperties properties;
    private static OpenSearchProductSearchGateway gateway;

    private static final UUID CAT_PHONE = UUID.randomUUID();
    private static final UUID CAT_SHIRT = UUID.randomUUID();
    private static final UUID CAT_TOY = UUID.randomUUID();
    private static final UUID SELLER_OK = UUID.randomUUID();
    private static final UUID SELLER_BANNED = UUID.randomUUID();

    private static final UUID PHONE_HIGH_ID = UUID.randomUUID();
    private static final UUID PHONE_MID_ID = UUID.randomUUID();
    private static final UUID PHONE_OUT_BAND_CHEAP_ID = UUID.randomUUID();
    private static final UUID SHIRT_ID = UUID.randomUUID();
    private static final UUID TOY_ID = UUID.randomUUID();
    private static final UUID HIDDEN_PHONE_ID = UUID.randomUUID();
    private static final UUID BANNED_SELLER_PHONE_ID = UUID.randomUUID();

    @BeforeAll
    static void setUpCluster() throws IOException {
        URI uri = URI.create(OPENSEARCH.getHttpHostAddress());
        HttpHost host = new HttpHost(uri.getScheme(), uri.getHost(), uri.getPort());
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        transport = ApacheHttpClient5TransportBuilder.builder(host)
                .setMapper(new JacksonJsonpMapper(mapper))
                .setHttpClientConfigCallback(org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder::disableContentCompression)
                .build();
        client = new OpenSearchClient(transport);

        properties = new ProductOpenSearchProperties();
        properties.setEngine("opensearch");
        properties.getOpensearch().setUris(List.of(OPENSEARCH.getHttpHostAddress()));
        properties.getOpensearch().setNumberOfReplicas(0);

        @SuppressWarnings("unchecked")
        ObjectProvider<com.example.product_service.search.service.ProductSearchReindexService> emptyProvider =
                mock(ObjectProvider.class);
        ProductSearchIndexManager indexManager = new ProductSearchIndexManager(client, properties, emptyProvider);
        indexManager.ensureReady();

        OrderInventoryClientAdapter inventoryMock = mock(OrderInventoryClientAdapter.class);
        when(inventoryMock.getCachedAvailabilityMap(anyList())).thenAnswer(inv -> Map.of(
                PHONE_HIGH_ID, 0,
                PHONE_MID_ID, 5,
                PHONE_OUT_BAND_CHEAP_ID, 8,
                SHIRT_ID, 12,
                TOY_ID, 4
        ));

        S3MediaStorage mediaMock = mock(S3MediaStorage.class);
        when(mediaMock.resolveReadUrl(anyString())).thenAnswer(inv -> "https://cdn.local/" + inv.getArgument(0));

        PublicProductSupport supportMock = mock(PublicProductSupport.class);
        when(supportMock.filterLiveSellableSellers(anyList())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<UUID> sellerIds = inv.getArgument(0);
            return sellerIds.stream().filter(SELLER_OK::equals).collect(java.util.stream.Collectors.toSet());
        });
        when(supportMock.getPublicCardSellerNames(anyList()))
                .thenReturn(Map.of(SELLER_OK, "Shop Công Nghệ", SELLER_BANNED, "Shop Banned"));
        PostgresProductSearchGateway fallbackMock = mock(PostgresProductSearchGateway.class);
        gateway = new OpenSearchProductSearchGateway(
                client, properties, inventoryMock, mediaMock, supportMock, fallbackMock);

        Instant baseTime = Instant.parse("2026-12-01T10:00:00Z");
        indexDoc(new ProductSearchDocument(
                PHONE_HIGH_ID, "Điện Thoại Thông Minh Đen", "Màn hình OLED 120Hz", CAT_PHONE, "Điện tử",
                SELLER_OK, "Shop Công Nghệ", 10_000_000L, "SELLING", true, "p/phone1.jpg",
                4.9, 120L, baseTime.plusSeconds(10), baseTime.plusSeconds(10)));
        indexDoc(new ProductSearchDocument(
                PHONE_MID_ID, "Điện thoại Phổ Thông Đỏ", "Màn hình LCD pin bền", CAT_PHONE, "Điện tử",
                SELLER_OK, "Shop Công Nghệ", 8_500_000L, "SELLING", true, "p/phone2.jpg",
                4.2, 15L, baseTime.plusSeconds(30), baseTime.plusSeconds(30)));
        indexDoc(new ProductSearchDocument(
                PHONE_OUT_BAND_CHEAP_ID, "Điện thoại Mini Giá Rẻ", "Nhỏ gọn nghe gọi", CAT_PHONE, "Điện tử",
                SELLER_OK, "Shop Công Nghệ", 1_500_000L, "SELLING", true, "p/phone3.jpg",
                4.0, 5L, baseTime.plusSeconds(40), baseTime.plusSeconds(40)));
        indexDoc(new ProductSearchDocument(
                SHIRT_ID, "Áo thun cotton", "Thoáng mát mùa hè", CAT_SHIRT, "Thời trang",
                SELLER_OK, "Shop Thời Trang", 150_000L, "SELLING", true, "p/shirt1.jpg",
                4.5, 22L, baseTime.plusSeconds(20), baseTime.plusSeconds(20)));
        indexDoc(new ProductSearchDocument(
                TOY_ID, "Đồ Chơi Lắp Ráp", "An toàn cho bé", CAT_TOY, "Mẹ và Bé",
                SELLER_OK, "Shop Bé Yêu", 320_000L, "SELLING", true, "p/toy1.jpg",
                4.7, 9L, baseTime.plusSeconds(25), baseTime.plusSeconds(25)));
        indexDoc(new ProductSearchDocument(
                HIDDEN_PHONE_ID, "Điện thoại Ẩn", "Hidden product", CAT_PHONE, "Điện tử",
                SELLER_OK, "Shop Công Nghệ", 5_000_000L, "HIDDEN", true, "p/hidden.jpg",
                5.0, 1L, baseTime.plusSeconds(50), baseTime.plusSeconds(50)));
        indexDoc(new ProductSearchDocument(
                BANNED_SELLER_PHONE_ID, "Điện thoại Cấm", "Banned seller", CAT_PHONE, "Điện tử",
                SELLER_BANNED, "Shop Bị Cấm", 4_000_000L, "SELLING", true, "p/banned.jpg",
                5.0, 1L, baseTime.plusSeconds(60), baseTime.plusSeconds(60)));
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (transport != null) {
            transport.close();
        }
    }

    private static void indexDoc(ProductSearchDocument doc) throws IOException {
        client.index(i -> i
                .index(properties.getOpensearch().getIndexAliasWrite())
                .id(doc.productId().toString())
                .document(doc)
                .refresh(Refresh.True));
    }

    @Test
    void enforcesVietnameseP37FoldingShortPrefixAndG06SellableFilters() {
        List<UUID> expectedPhones = List.of(PHONE_OUT_BAND_CHEAP_ID, PHONE_MID_ID, PHONE_HIGH_ID);
        for (String variant : List.of("dien thoai", "Điện Thoại", "ĐIỆN THOẠI")) {
            Page<ProductCardResponse> page = gateway.searchPublicProducts(
                    new ProductSearchCriteria(variant, null, null, null, null),
                    PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "createdAt")));
            assertEquals(expectedPhones, page.getContent().stream().map(ProductCardResponse::getProductId).toList(),
                    "P-37 equivalence failed for query: " + variant);
        }

        // Short 2-character Vietnamese keyword (ao -> Áo thun cotton)
        Page<ProductCardResponse> shortShirt = gateway.searchPublicProducts(
                new ProductSearchCriteria("ao", null, null, null, null),
                PageRequest.of(0, 20));
        assertEquals(List.of(SHIRT_ID),
                shortShirt.getContent().stream().map(ProductCardResponse::getProductId).toList());

        // đ -> d mapping
        Page<ProductCardResponse> dMapping = gateway.searchPublicProducts(
                new ProductSearchCriteria("do choi", null, null, null, null),
                PageRequest.of(0, 20));
        assertEquals(List.of(TOY_ID),
                dMapping.getContent().stream().map(ProductCardResponse::getProductId).toList());
    }

    @Test
    void supportsGlobalRatingSortPriceRangeAndRecommendations() {
        Page<ProductCardResponse> byRating = gateway.searchPublicProducts(
                new ProductSearchCriteria(null, null, null, null, null),
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "ratingAverage")));
        assertEquals(List.of(PHONE_HIGH_ID, TOY_ID, SHIRT_ID, PHONE_MID_ID, PHONE_OUT_BAND_CHEAP_ID),
                byRating.getContent().stream().map(ProductCardResponse::getProductId).toList());

        Page<ProductCardResponse> priceFiltered = gateway.searchPublicProducts(
                new ProductSearchCriteria(null, CAT_PHONE, SELLER_OK, 2_000_000L, 9_000_000L),
                PageRequest.of(0, 20, Sort.by(Sort.Direction.ASC, "priceVnd")));
        assertEquals(List.of(PHONE_MID_ID),
                priceFiltered.getContent().stream().map(ProductCardResponse::getProductId).toList());

        // /related excludes source and non-sellable, puts IN_STOCK items first
        List<ProductCardResponse> related = gateway.getRelatedProducts(PHONE_HIGH_ID, 8);
        assertFalse(related.isEmpty());
        assertFalse(related.stream().anyMatch(c -> c.getProductId().equals(HIDDEN_PHONE_ID)));
        assertFalse(related.stream().anyMatch(c -> c.getProductId().equals(BANNED_SELLER_PHONE_ID)));

        // /alternatives prioritizes +/-30% price band (PHONE_MID_ID = 8.5M) over 1.5M and keeps IN_STOCK only
        List<ProductCardResponse> alternatives = gateway.getAlternativeProducts(PHONE_HIGH_ID, 6);
        assertEquals(List.of(PHONE_MID_ID, PHONE_OUT_BAND_CHEAP_ID),
                alternatives.stream().map(ProductCardResponse::getProductId).toList());

        assertThrows(ProductNotFoundException.class, () -> gateway.getRelatedProducts(HIDDEN_PHONE_ID, 8));
        assertThrows(ProductNotFoundException.class, () -> gateway.getAlternativeProducts(BANNED_SELLER_PHONE_ID, 6));
    }
}
