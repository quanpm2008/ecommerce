package com.example.product_service.client.order;

import com.example.product_service.client.order.dto.InitInventoryRequest;
import com.example.product_service.client.order.dto.InventoryAvailabilityDto;
import com.example.product_service.client.order.dto.InventoryDetailDto;
import com.example.product_service.client.order.dto.ProductSoldCountDto;
import com.example.product_service.client.order.dto.ReviewEligibilityDto;
import com.example.product_service.common.response.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Component
public class OrderInventoryClientAdapter {

    private static final long SOLD_COUNTS_TTL_MS = 60_000L;
    private static final long SOLD_COUNTS_ERROR_BACKOFF_MS = 10_000L;

    private final OrderInventoryClient orderInventoryClient;
    private final InventoryAvailabilityCache availabilityCache;
    private final Object soldCountsLock = new Object();
    private volatile Map<UUID, Long> cachedSoldCounts = Collections.emptyMap();
    private volatile long soldCountsExpiresAtMillis = 0L;

    @Autowired
    public OrderInventoryClientAdapter(
            OrderInventoryClient orderInventoryClient,
            InventoryAvailabilityCache availabilityCache) {
        this.orderInventoryClient = orderInventoryClient;
        this.availabilityCache = availabilityCache;
    }

    public OrderInventoryClientAdapter(OrderInventoryClient orderInventoryClient) {
        this(orderInventoryClient, new InventoryAvailabilityCache(new InventoryAvailabilityCacheProperties()));
    }

    public void initInventory(UUID productId, UUID sellerId, Integer onHandQuantity, String key) {
        InitInventoryRequest request = InitInventoryRequest.builder()
                .productId(productId)
                .sellerId(sellerId)
                .onHandQuantity(onHandQuantity != null ? onHandQuantity : 0)
                .build();
        try {
            orderInventoryClient.initInventory(key, request);
        } catch (Exception e) {
            log.error("Failed to initialize inventory for product {}: {}", productId, e.getMessage(), e);
            throw e;
        }
    }

    public Map<UUID, Integer> getAvailabilityMap(List<UUID> productIds) {
        return fetchAvailabilityFromOrder(productIds).orElse(Collections.emptyMap());
    }

    /**
     * Fetches availability through {@link InventoryAvailabilityCache} for public display cards.
     * Falls back directly to live lookups when caching is disabled or upstream calls fail.
     */
    public Map<UUID, Integer> getCachedAvailabilityMap(List<UUID> productIds) {
        return availabilityCache.getOrFetch(productIds, this::fetchAvailabilityFromOrder);
    }

    public boolean isDetailCacheEnabled() {
        return availabilityCache.isDetailCacheEnabled();
    }

    /**
     * Fetches sold quantities per product from order-service with a 60s in-memory TTL cache.
     */
    public Map<UUID, Long> getCachedSoldCountMap() {
        long now = System.currentTimeMillis();
        if (now < soldCountsExpiresAtMillis) {
            return cachedSoldCounts;
        }
        synchronized (soldCountsLock) {
            now = System.currentTimeMillis();
            if (now < soldCountsExpiresAtMillis) {
                return cachedSoldCounts;
            }
            try {
                ApiResponse<List<ProductSoldCountDto>> response = orderInventoryClient.getSoldCounts();
                if (response != null && response.getData() != null) {
                    Map<UUID, Long> fresh = response.getData().stream()
                            .filter(dto -> dto.getProductId() != null)
                            .collect(Collectors.toUnmodifiableMap(
                                    ProductSoldCountDto::getProductId,
                                    dto -> dto.getSoldCount() != null ? dto.getSoldCount() : 0L,
                                    Long::sum
                            ));
                    cachedSoldCounts = fresh;
                    soldCountsExpiresAtMillis = System.currentTimeMillis() + SOLD_COUNTS_TTL_MS;
                    return fresh;
                }
            } catch (Exception e) {
                log.warn("Failed to fetch sold counts from Order Service: {}", e.getMessage());
            }
            soldCountsExpiresAtMillis = System.currentTimeMillis() + SOLD_COUNTS_ERROR_BACKOFF_MS;
            return cachedSoldCounts;
        }
    }

    private Optional<Map<UUID, Integer>> fetchAvailabilityFromOrder(List<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Optional.of(Collections.emptyMap());
        }
        try {
            ApiResponse<List<InventoryAvailabilityDto>> response = orderInventoryClient.getAvailability(productIds);
            if (response != null && response.getData() != null) {
                return Optional.of(response.getData().stream()
                        .collect(Collectors.toMap(
                                InventoryAvailabilityDto::getProductId,
                                dto -> dto.getAvailableQuantity() != null ? dto.getAvailableQuantity() : 0,
                                (existing, replacement) -> existing
                        )));
            }
        } catch (Exception e) {
            log.error("Failed to fetch inventory availability from Order Service: {}", e.getMessage(), e);
        }
        return Optional.empty();
    }

    public Map<UUID, InventoryDetailDto> getDetailMap(List<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            ApiResponse<List<InventoryDetailDto>> response = orderInventoryClient.getDetails(productIds);
            if (response != null && response.getData() != null) {
                return response.getData().stream()
                        .collect(Collectors.toMap(
                                InventoryDetailDto::getProductId,
                                dto -> dto,
                                (existing, replacement) -> existing
                        ));
            }
        } catch (Exception e) {
            log.error("Failed to fetch inventory details from Order Service: {}", e.getMessage(), e);
        }
        return Collections.emptyMap();
    }

    public ReviewEligibilityDto checkReviewEligibility(UUID orderItemId, UUID customerId) {
        try {
            ApiResponse<ReviewEligibilityDto> response = orderInventoryClient.checkReviewEligibility(orderItemId, customerId);
            if (response != null && response.getData() != null) {
                return response.getData();
            }
        } catch (Exception e) {
            log.error("Failed to check review eligibility: {}", e.getMessage(), e);
        }
        return ReviewEligibilityDto.builder()
                .eligible(false)
                .build();
    }
}
