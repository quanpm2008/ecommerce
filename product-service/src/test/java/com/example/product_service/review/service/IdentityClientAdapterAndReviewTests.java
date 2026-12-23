package com.example.product_service.review.service;

import com.example.product_service.client.identity.IdentityClient;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.client.identity.dto.SellerPublicSummaryDto;
import com.example.product_service.client.order.OrderInventoryClientAdapter;
import com.example.product_service.client.order.dto.ReviewEligibilityDto;
import com.example.product_service.common.response.ApiResponse;
import com.example.product_service.media.common.MediaPurpose;
import com.example.product_service.product.exception.ProductMediaInvalidException;
import com.example.product_service.product.exception.ProductNotFoundException;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.review.dto.CreateReviewRequest;
import com.example.product_service.review.dto.ReviewSummaryDto;
import com.example.product_service.review.exception.ReviewNotAllowedException;
import com.example.product_service.review.repository.ReviewRepository;
import com.example.product_service.search.service.ProductSearchOutbox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import feign.FeignException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IdentityClientAdapterAndReviewTests {

    @Mock IdentityClient identityClient;
    @Mock ReviewRepository reviewRepository;
    @Mock ProductRepository productRepository;
    @Mock OrderInventoryClientAdapter orderInventoryClientAdapter;
    @Mock ProductSearchOutbox productSearchOutbox;

    @Test
    void identityAdapterEnforcesPermissionsAndActiveStatus() {
        IdentityClientAdapter adapter = new IdentityClientAdapter(identityClient);
        UUID userId = UUID.randomUUID();

        when(identityClient.authorizationContext()).thenReturn(ApiResponse.of(
                new IdentityClient.SellerAuthorization(userId, "CUSTOMER", "BANNED", true, List.of("review:write:own"))));
        ResponseStatusException banned = assertThrows(ResponseStatusException.class, adapter::requireCustomerForReview);
        assertEquals(HttpStatus.FORBIDDEN, banned.getStatusCode());

        when(identityClient.authorizationContext()).thenReturn(ApiResponse.of(
                new IdentityClient.SellerAuthorization(userId, "ADMIN", "ACTIVE", true, List.of("operations:read:any"))));
        assertEquals(userId, adapter.requirePermission("operations:read:any"));
        assertThrows(ResponseStatusException.class, () -> adapter.requirePermission("product:moderate"));
        assertThrows(ResponseStatusException.class, () ->
                adapter.requireMediaUploadPermission(List.of(MediaPurpose.PRODUCT_MEDIA)));
    }

    @Test
    void reviewServiceRejectsMoreThanOneVideo() {
        ReviewServiceImpl reviewService = new ReviewServiceImpl(
                reviewRepository, productRepository, orderInventoryClientAdapter, productSearchOutbox);
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();

        when(productRepository.existsById(productId)).thenReturn(true);
        when(reviewRepository.existsByOrderItemId(orderItemId)).thenReturn(false);
        when(reviewRepository.existsByCustomerIdAndProductId(customerId, productId)).thenReturn(false);
        when(orderInventoryClientAdapter.checkReviewEligibility(orderItemId, customerId))
                .thenReturn(ReviewEligibilityDto.builder().eligible(true).productId(productId).build());

        CreateReviewRequest request = CreateReviewRequest.builder()
                .orderItemId(orderItemId)
                .rating(5)
                .content("Tốt")
                .mediaObjectKeys(List.of("tmp/review_media/a.mp4", "tmp/review_media/b.mp4"))
                .build();

        assertThrows(ProductMediaInvalidException.class, () ->
                reviewService.createReview(customerId, productId, request));
    }

    @Test
    void reviewServiceRejectsOrderItemOfAnotherProduct() {
        ReviewServiceImpl reviewService = new ReviewServiceImpl(
                reviewRepository, productRepository, orderInventoryClientAdapter, productSearchOutbox);
        UUID customerId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID orderItemId = UUID.randomUUID();

        when(productRepository.existsById(productId)).thenReturn(true);
        when(reviewRepository.existsByOrderItemId(orderItemId)).thenReturn(false);
        when(reviewRepository.existsByCustomerIdAndProductId(customerId, productId)).thenReturn(false);
        when(orderInventoryClientAdapter.checkReviewEligibility(orderItemId, customerId)).thenReturn(
                ReviewEligibilityDto.builder().eligible(true).productId(UUID.randomUUID()).orderStatus("CONFIRMED").build());

        CreateReviewRequest request = CreateReviewRequest.builder().orderItemId(orderItemId).rating(5).build();

        assertThrows(ReviewNotAllowedException.class, () ->
                reviewService.createReview(customerId, productId, request));
        verify(reviewRepository, never()).save(any());
    }

    @Test
    void identityAdapterChunksSellerNameBatchesAt100Ids() {
        IdentityClientAdapter adapter = new IdentityClientAdapter(identityClient);
        List<UUID> ids = IntStream.range(0, 105).mapToObj(i -> UUID.randomUUID()).toList();
        UUID firstId = ids.getFirst();
        UUID lastId = ids.getLast();

        when(identityClient.getSellerPublicSummaries(anyList()))
                .thenReturn(ApiResponse.of(List.of(new SellerPublicSummaryDto(firstId, "Shop A"))))
                .thenReturn(ApiResponse.of(List.of(new SellerPublicSummaryDto(lastId, "Shop B"))));

        Map<UUID, String> names = adapter.getSellerNames(ids);
        assertEquals("Shop A", names.get(firstId));
        assertEquals("Shop B", names.get(lastId));
        verify(identityClient, times(2)).getSellerPublicSummaries(anyList());
    }

    @Test
    void publicSellerRequiresCurrentVisibilityAndDistinguishesUpstreamFailure() {
        var adapter = new IdentityClientAdapter(identityClient);
        var sellerId = UUID.randomUUID();
        var missing = mock(FeignException.class);
        var unavailable = mock(FeignException.class);
        when(missing.status()).thenReturn(404);
        when(unavailable.status()).thenReturn(503);
        when(identityClient.getSellerPublic(sellerId)).thenThrow(missing).thenThrow(unavailable);

        assertThrows(ProductNotFoundException.class, () -> adapter.requirePublicSeller(sellerId));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(ResponseStatusException.class, () -> adapter.requirePublicSeller(sellerId)).getStatusCode());
        verify(identityClient, never()).getSellerStatuses(anyList());
    }

    @Test
    void ratingSummaryUsesCountsWeightedByStarAndIncludesEmptyBuckets() {
        var reviews = new ReviewServiceImpl(reviewRepository, productRepository, orderInventoryClientAdapter, productSearchOutbox);
        var product = UUID.randomUUID();
        var five = mock(ReviewRepository.StarCount.class);
        var three = mock(ReviewRepository.StarCount.class);
        when(five.getRating()).thenReturn(5);
        when(five.getTotal()).thenReturn(2L);
        when(three.getRating()).thenReturn(3);
        when(three.getTotal()).thenReturn(1L);
        when(reviewRepository.countReviewsGroupedByStar(product)).thenReturn(List.of(five, three));

        var summary = reviews.getProductReviewSummary(product);
        assertEquals(4.3, summary.getRatingAverage());
        assertEquals(3L, summary.getRatingCount());
        assertEquals(Map.of("1", 0L, "2", 0L, "3", 1L, "4", 0L, "5", 2L), summary.getCountByStar());
    }

    @Test
    void reviewServiceBatchesRatingAggregatesAndDefaultsMissing() {
        ReviewServiceImpl reviewService = new ReviewServiceImpl(
                reviewRepository, productRepository, orderInventoryClientAdapter, productSearchOutbox);
        UUID ratedId = UUID.randomUUID();
        UUID unratedId = UUID.randomUUID();

        ReviewRepository.ProductRatingAggregate agg = new ReviewRepository.ProductRatingAggregate() {
            @Override public UUID getProductId() { return ratedId; }
            @Override public Double getAverageRating() { return 4.36; }
            @Override public Long getRatingCount() { return 7L; }
        };
        when(reviewRepository.aggregateRatingsByProductIds(List.of(ratedId, unratedId)))
                .thenReturn(List.of(agg));

        Map<UUID, ReviewSummaryDto> summaries = reviewService.getProductReviewSummaries(List.of(ratedId, unratedId));
        assertEquals(4.4, summaries.get(ratedId).getRatingAverage());
        assertEquals(7L, summaries.get(ratedId).getRatingCount());
        assertEquals(0.0, summaries.get(unratedId).getRatingAverage());
        assertEquals(0L, summaries.get(unratedId).getRatingCount());
    }
}
