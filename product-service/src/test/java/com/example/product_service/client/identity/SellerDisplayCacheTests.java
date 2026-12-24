package com.example.product_service.client.identity;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SellerDisplayCacheTests {

    @Test
    void returnsCachedNamesAndFetchesOnlyMissingNames() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        IdentityClientAdapter identity = mock(IdentityClientAdapter.class);
        when(redis.opsForValue()).thenReturn(values);
        UUID cachedId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();
        when(values.multiGet(List.of(key(cachedId), key(missingId))))
                .thenReturn(java.util.Arrays.asList("Cached shop", null));
        when(identity.getSellerNames(List.of(missingId))).thenReturn(Map.of(missingId, "Fresh shop"));

        var cache = new SellerDisplayCache(redis, identity, true);
        assertEquals(Map.of(cachedId, "Cached shop", missingId, "Fresh shop"),
                cache.getPublicCardSellerNames(List.of(cachedId, missingId)));

        verify(identity).getSellerNames(List.of(missingId));
        verify(values).set(key(missingId), "Fresh shop", Duration.ofSeconds(60));
    }

    @Test
    void redisFailureFallsBackToIdentityAndStillReturnsNames() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        IdentityClientAdapter identity = mock(IdentityClientAdapter.class);
        when(redis.opsForValue()).thenReturn(values);
        UUID sellerId = UUID.randomUUID();
        when(values.multiGet(List.of(key(sellerId)))).thenThrow(new DataAccessResourceFailureException("offline"));
        when(identity.getSellerNames(List.of(sellerId))).thenReturn(Map.of(sellerId, "Fresh shop"));

        assertEquals(Map.of(sellerId, "Fresh shop"),
                new SellerDisplayCache(redis, identity, true).getPublicCardSellerNames(List.of(sellerId)));
        verify(identity).getSellerNames(List.of(sellerId));
    }

    @Test
    void redisWriteFailureDoesNotAffectIdentityResponse() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        IdentityClientAdapter identity = mock(IdentityClientAdapter.class);
        when(redis.opsForValue()).thenReturn(values);
        UUID sellerId = UUID.randomUUID();
        when(values.multiGet(List.of(key(sellerId)))).thenReturn(java.util.Collections.singletonList(null));
        when(identity.getSellerNames(List.of(sellerId))).thenReturn(Map.of(sellerId, "Fresh shop"));
        org.mockito.Mockito.doThrow(new DataAccessResourceFailureException("offline"))
                .when(values).set(key(sellerId), "Fresh shop", Duration.ofSeconds(60));

        assertEquals(Map.of(sellerId, "Fresh shop"),
                new SellerDisplayCache(redis, identity, true).getPublicCardSellerNames(List.of(sellerId)));
    }

    @Test
    void disabledCacheReadsIdentityWithoutRedisAccess() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        IdentityClientAdapter identity = mock(IdentityClientAdapter.class);
        UUID sellerId = UUID.randomUUID();
        when(identity.getSellerNames(List.of(sellerId))).thenReturn(Map.of(sellerId, "Fresh shop"));

        assertEquals(Map.of(sellerId, "Fresh shop"),
                new SellerDisplayCache(redis, identity, false).getPublicCardSellerNames(List.of(sellerId)));
        verify(redis, never()).opsForValue();
    }

    private static String key(UUID id) {
        return SellerDisplayCache.KEY_PREFIX + id;
    }
}
