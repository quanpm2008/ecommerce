package com.example.product_service.client.order;

import com.example.product_service.client.order.dto.InventoryAvailabilityDto;
import com.example.product_service.common.response.ApiResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderInventoryClientAdapterTests {

    @Mock
    private OrderInventoryClient orderInventoryClient;

    @Test
    void liveAvailabilityBypassesCacheWhileCachedAvailabilityCachesOnlyValidResponses() {
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        InventoryAvailabilityCacheProperties props = new InventoryAvailabilityCacheProperties();
        props.setEnabled(true);
        props.setTtlMs(5_000L);
        props.setMaxEntries(100);
        props.setIncludeDetail(false);

        InventoryAvailabilityCache cache = new InventoryAvailabilityCache(
                props, Clock.fixed(Instant.parse("2026-12-13T05:00:00Z"), ZoneOffset.UTC));
        OrderInventoryClientAdapter adapter = new OrderInventoryClientAdapter(orderInventoryClient, cache);

        assertFalse(adapter.isDetailCacheEnabled());

        when(orderInventoryClient.getAvailability(List.of(p1)))
                .thenReturn(ApiResponse.of(List.of(InventoryAvailabilityDto.builder()
                        .productId(p1).availableQuantity(6).build())));
        assertEquals(Map.of(p1, 6), adapter.getCachedAvailabilityMap(List.of(p1)));
        assertEquals(Map.of(p1, 6), adapter.getCachedAvailabilityMap(List.of(p1)));
        verify(orderInventoryClient, times(1)).getAvailability(List.of(p1));

        // getAvailabilityMap stays strictly live (detail/admin callers never reuse cached values).
        when(orderInventoryClient.getAvailability(List.of(p1)))
                .thenReturn(ApiResponse.of(List.of(InventoryAvailabilityDto.builder()
                        .productId(p1).availableQuantity(2).build())));
        assertEquals(Map.of(p1, 2), adapter.getAvailabilityMap(List.of(p1)));
        verify(orderInventoryClient, times(2)).getAvailability(List.of(p1));

        // Upstream exception fails open without writing a 0 poisoned entry into cache.
        when(orderInventoryClient.getAvailability(List.of(p2)))
                .thenThrow(new RuntimeException("order timeout"))
                .thenReturn(ApiResponse.of(List.of(InventoryAvailabilityDto.builder()
                        .productId(p2).availableQuantity(9).build())));
        assertTrue(adapter.getCachedAvailabilityMap(List.of(p2)).isEmpty());
        assertEquals(Map.of(p2, 9), adapter.getCachedAvailabilityMap(List.of(p2)));
        verify(orderInventoryClient, times(2)).getAvailability(List.of(p2));
    }
}
