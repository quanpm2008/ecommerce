package com.example.product_service.product.service;

import com.example.product_service.category.entity.Category;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.identity.SellerDisplayCache;
import com.example.product_service.common.AdminAuditTrail;
import com.example.product_service.client.notification.NotificationClient;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.client.order.dto.InventoryDetailDto;
import com.example.product_service.media.common.MediaType;
import com.example.product_service.media.service.S3MediaStorage;
import com.example.product_service.product.dto.SellerPublicDto;
import com.example.product_service.product.dto.model.MediaItem;
import com.example.product_service.product.dto.request.RemoveProductRequest;
import com.example.product_service.product.entity.Product;
import com.example.product_service.product.enums.ProductStatus;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.exception.RestoreWindowExpiredException;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.product.validator.ProductValidator;
import com.example.product_service.review.dto.ReviewSummaryDto;
import com.example.product_service.review.service.ReviewService;
import com.example.product_service.search.service.PostgresProductSearchGateway;
import com.example.product_service.search.service.ProductSearchOutbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProductServiceImplTests {

    @Mock ProductRepository productRepository;
    @Mock CategoryRepository categoryRepository;
    @Mock ReviewService reviewService;
    @Mock IdentityClientAdapter identityClientAdapter;
    @Mock SellerDisplayCache sellerDisplayCache;
    @Mock OrderInventoryClientAdapter orderInventoryClientAdapter;
    @Mock NotificationClient notificationClient;
    @Mock ProductInventoryProvision inventoryProvision;
    @Mock ProductSaleEvidence saleEvidence;
    @Mock AdminAuditTrail auditTrail;
    @Mock S3MediaStorage s3MediaStorage;
    @Mock ProductSearchOutbox productSearchOutbox;

    private ProductServiceImpl service;

    @BeforeEach
    void setUp() {
        lenient().when(s3MediaStorage.resolveReadUrl(anyString())).thenAnswer(inv -> inv.getArgument(0));
        ProductValidator validator = new ProductValidator();
        PublicProductSupport publicProductSupport = new PublicProductSupport(
                productRepository,
                reviewService,
                identityClientAdapter,
                sellerDisplayCache,
                orderInventoryClientAdapter,
                validator,
                s3MediaStorage
        );
        PostgresProductSearchGateway postgresSearchGateway = new PostgresProductSearchGateway(
                productRepository,
                publicProductSupport,
                identityClientAdapter
        );
        service = new ProductServiceImpl(
                productRepository,
                categoryRepository,
                validator,
                reviewService,
                identityClientAdapter,
                orderInventoryClientAdapter,
                notificationClient,
                inventoryProvision,
                saleEvidence,
                auditTrail,
                s3MediaStorage,
                new ObjectMapper(),
                postgresSearchGateway,
                productSearchOutbox
        );
    }

    @Test
    void searchPublicProductsValidatesPriceRangeAndPageSize() {
        assertThrows(IllegalArgumentException.class, () ->
                service.searchPublicProducts(null, null, null, 500L, 100L, PageRequest.of(0, 20)));
        assertThrows(IllegalArgumentException.class, () ->
                service.searchPublicProducts(null, null, null, null, null, PageRequest.of(0, 101)));
    }

    @Test
    void searchPublicProductsReturnsEmptyWhenNoSellableSellersExist() {
        UUID bannedSeller = UUID.randomUUID();
        when(productRepository.findDistinctSellerIdsByStatus(ProductStatus.SELLING))
                .thenReturn(List.of(bannedSeller));
        when(identityClientAdapter.getSellableMap(List.of(bannedSeller)))
                .thenReturn(Map.of(bannedSeller, false));

        var result = service.searchPublicProducts(null, null, null, null, null, PageRequest.of(0, 20));
        assertTrue(result.getData().isEmpty());
        assertEquals(0L, result.getMeta().getTotalItems());
        verify(productRepository, never()).findAll(any(Specification.class), any(Pageable.class));
    }

    @Test
    void searchPublicProductsBatchesReviewsAndSellerNamesWithoutPerItemCalls() {
        UUID sellerId = UUID.randomUUID();
        UUID catId = UUID.randomUUID();
        UUID p1Id = UUID.randomUUID();
        UUID p2Id = UUID.randomUUID();

        Product p1 = Product.builder()
                .productId(p1Id).sellerId(sellerId).categoryId(catId)
                .productName("Áo thun 1").priceVnd(150_000L).status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("1.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build();
        Product p2 = Product.builder()
                .productId(p2Id).sellerId(sellerId).categoryId(catId)
                .productName("Áo thun 2").priceVnd(200_000L).status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("2.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build();

        when(productRepository.findDistinctSellerIdsByStatus(ProductStatus.SELLING)).thenReturn(List.of(sellerId));
        when(identityClientAdapter.getSellableMap(List.of(sellerId))).thenReturn(Map.of(sellerId, true));
        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(p1, p2), PageRequest.of(0, 20), 2));
        when(orderInventoryClientAdapter.getCachedAvailabilityMap(List.of(p1Id, p2Id)))
                .thenReturn(Map.of(p1Id, 5, p2Id, 0));
        when(sellerDisplayCache.getPublicCardSellerNames(List.of(sellerId)))
                .thenReturn(Map.of(sellerId, "Shop Batch"));
        when(reviewService.getProductReviewSummaries(List.of(p1Id, p2Id)))
                .thenReturn(Map.of(
                        p1Id, ReviewSummaryDto.builder().ratingAverage(4.6).ratingCount(10L).build(),
                        p2Id, ReviewSummaryDto.builder().ratingAverage(0.0).ratingCount(0L).build()
                ));

        var page = service.searchPublicProducts("ao", null, null, null, null, PageRequest.of(0, 20));
        assertEquals(2, page.getData().size());
        assertEquals("Shop Batch", page.getData().get(0).getSellerName());
        assertEquals("IN_STOCK", page.getData().get(0).getStockStatus());
        assertEquals(4.6, page.getData().get(0).getRatingAverage());
        assertEquals("OUT_OF_STOCK", page.getData().get(1).getStockStatus());

        verify(reviewService, times(1)).getProductReviewSummaries(List.of(p1Id, p2Id));
        verify(sellerDisplayCache, times(1)).getPublicCardSellerNames(List.of(sellerId));
        verify(reviewService, never()).getProductReviewSummary(any());
        verify(identityClientAdapter, never()).getSellerPublic(any());
    }

    @Test
    void getProductDetailRejectsHiddenAndNonSellableAndCapsMaxPerOrderAt99() {
        UUID productId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();

        Product hidden = Product.builder().productId(productId).sellerId(sellerId).status(ProductStatus.HIDDEN).build();
        when(productRepository.findDetailById(productId)).thenReturn(Optional.of(hidden));
        assertThrows(ProductNotFoundException.class, () -> service.getProductDetail(productId));

        Product selling = Product.builder()
                .productId(productId)
                .sellerId(sellerId)
                .categoryId(categoryId)
                .category(Category.builder().categoryId(categoryId).categoryName("Tech").build())
                .productName("Điện thoại")
                .priceVnd(100000L)
                .status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("a.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build();
        when(productRepository.findDetailById(productId)).thenReturn(Optional.of(selling));
        when(identityClientAdapter.requirePublicSeller(sellerId))
                .thenThrow(new ProductNotFoundException("Seller unavailable"))
                .thenReturn(SellerPublicDto.builder().sellerId(sellerId).sellerName("Shop").build());
        assertThrows(ProductNotFoundException.class, () -> service.getProductDetail(productId));

        when(orderInventoryClientAdapter.getAvailabilityMap(List.of(productId))).thenReturn(Map.of(productId, 150));
        when(reviewService.getProductReviewSummaries(List.of(productId))).thenReturn(
                Map.of(productId, ReviewSummaryDto.builder().ratingAverage(4.5).ratingCount(2L).build()));

        var detail = service.getProductDetail(productId);
        assertEquals(99, detail.getMaxPerOrder());
        assertEquals(150, detail.getAvailableQuantity());
        assertEquals(4.5, detail.getRatingAverage());
        assertEquals(2L, detail.getRatingCount());
        assertEquals("Tech", detail.getCategory().getCategoryName());
        verify(identityClientAdapter, never()).isSellerSellable(sellerId);
        verify(identityClientAdapter, never()).getSellerPublic(sellerId);
        verify(orderInventoryClientAdapter, never()).getCachedAvailabilityMap(anyList());
    }

    @Test
    void getProductDetailPropagatesReadSigningUnavailableAs503() {
        UUID productId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        Product product = Product.builder().productId(productId).sellerId(sellerId).categoryId(categoryId)
                .status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("image.png").mediaType(MediaType.IMAGE)
                        .sortOrder(1).isCover(true).build())).build();
        when(productRepository.findDetailById(productId)).thenReturn(Optional.of(product));
        when(identityClientAdapter.requirePublicSeller(sellerId))
                .thenReturn(SellerPublicDto.builder().sellerId(sellerId).sellerName("Shop").build());
        when(reviewService.getProductReviewSummaries(List.of(productId)))
                .thenReturn(Map.of(productId, ReviewSummaryDto.builder().ratingCount(0L).build()));
        when(orderInventoryClientAdapter.getAvailabilityMap(List.of(productId))).thenReturn(Map.of());
        var unavailable = new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "Media storage is not available");
        when(s3MediaStorage.resolveReadUrl("image.png")).thenThrow(unavailable);
        assertSame(unavailable, assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> service.getProductDetail(productId)));
    }

    @Test
    void getSellerProductsFiltersByStockStatus() {
        UUID sellerId = UUID.randomUUID();
        UUID catId = UUID.randomUUID();
        UUID inStockId = UUID.randomUUID();
        UUID outStockId = UUID.randomUUID();

        Product p1 = Product.builder().productId(inStockId).sellerId(sellerId).categoryId(catId).productName("P1").priceVnd(1000L).status(ProductStatus.SELLING).build();
        Product p2 = Product.builder().productId(outStockId).sellerId(sellerId).categoryId(catId).productName("P2").priceVnd(1000L).status(ProductStatus.SELLING).build();

        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(p1, p2), PageRequest.of(0, 10), 2));
        when(orderInventoryClientAdapter.getDetailMap(List.of(inStockId, outStockId))).thenReturn(Map.of(
                inStockId, InventoryDetailDto.builder().availableQuantity(5).onHandQuantity(5).reservedQuantity(0).build(),
                outStockId, InventoryDetailDto.builder().availableQuantity(0).onHandQuantity(2).reservedQuantity(2).build()
        ));
        when(categoryRepository.findAllById(List.of(catId))).thenReturn(List.of(Category.builder().categoryId(catId).categoryName("Cat").build()));

        var outOfStock = service.getSellerProducts(sellerId, null, "OUT_OF_STOCK", null, null, PageRequest.of(0, 10));
        assertEquals(1, outOfStock.getData().size());
        assertEquals(outStockId, outOfStock.getData().getFirst().getProductId());
    }

    @Test
    void removeProductRejectsEmptyOtherReasonAndRestoreEnforcesExact30DayWindow() {
        UUID productId = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () ->
                service.removeProductByAdmin(UUID.randomUUID(), productId, new RemoveProductRequest("Khác")));
        assertThrows(IllegalArgumentException.class, () ->
                service.removeProductByAdmin(UUID.randomUUID(), productId, new RemoveProductRequest("Khác:   ")));

        Product expired = Product.builder()
                .productId(productId)
                .status(ProductStatus.REMOVED)
                .removedAt(OffsetDateTime.now().minusDays(30).minusHours(1))
                .build();
        when(productRepository.findById(productId)).thenReturn(Optional.of(expired));
        assertThrows(RestoreWindowExpiredException.class, () -> service.restoreProductByAdmin(UUID.randomUUID(), productId));
    }

    @Test
    void getRelatedAndAlternativeProductsEnforceSellableAndInStock() {
        UUID sourceId = UUID.randomUUID();
        UUID categoryId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID altInBandId = UUID.randomUUID();
        UUID altOutOfStockId = UUID.randomUUID();

        Product source = Product.builder()
                .productId(sourceId).sellerId(sellerId).categoryId(categoryId)
                .productName("Tai nghe A").priceVnd(1_000_000L).status(ProductStatus.SELLING)
                .build();
        Product inBand = Product.builder()
                .productId(altInBandId).sellerId(sellerId).categoryId(categoryId)
                .productName("Tai nghe B").priceVnd(1_100_000L).status(ProductStatus.SELLING)
                .media(List.of(MediaItem.builder().objectKey("b.jpg").mediaType(MediaType.IMAGE).sortOrder(1).isCover(true).build()))
                .build();
        Product outOfStock = Product.builder()
                .productId(altOutOfStockId).sellerId(sellerId).categoryId(categoryId)
                .productName("Tai nghe C").priceVnd(1_050_000L).status(ProductStatus.SELLING)
                .build();

        when(productRepository.findById(sourceId)).thenReturn(Optional.of(source));
        when(identityClientAdapter.isSellerSellable(sellerId)).thenReturn(true);
        when(productRepository.findDistinctSellerIdsByStatus(ProductStatus.SELLING)).thenReturn(List.of(sellerId));
        when(identityClientAdapter.getSellableMap(List.of(sellerId))).thenReturn(Map.of(sellerId, true));
        when(productRepository.findByCategoryIdAndStatusAndProductIdNot(eq(categoryId), eq(ProductStatus.SELLING), eq(sourceId), any()))
                .thenReturn(List.of(inBand, outOfStock));
        when(productRepository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(outOfStock, inBand)));
        when(orderInventoryClientAdapter.getCachedAvailabilityMap(anyList()))
                .thenReturn(Map.of(altInBandId, 3, altOutOfStockId, 0));
        when(sellerDisplayCache.getPublicCardSellerNames(List.of(sellerId)))
                .thenReturn(Map.of(sellerId, "Shop Audio"));
        when(reviewService.getProductReviewSummaries(anyList())).thenReturn(Map.of());

        var related = service.getRelatedProducts(sourceId, 8);
        assertEquals(2, related.size());
        assertEquals(altInBandId, related.getFirst().getProductId());

        var alternatives = service.getAlternativeProducts(sourceId, 6);
        assertEquals(1, alternatives.size());
        assertEquals(altInBandId, alternatives.getFirst().getProductId());
        assertEquals("IN_STOCK", alternatives.getFirst().getStockStatus());
    }
}
