package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class VisibleCategoryCacheTests {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Instant now = Instant.parse("2026-12-24T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);

    private VisibleCategoryCache enabledCache() {
        when(redis.opsForValue()).thenReturn(values);
        return new VisibleCategoryCache(redis, mapper, clock, true);
    }

    @Test
    void putCapsRedisExpiryAtThirtySecondsFromReadStart() {
        VisibleCategoryCache cache = enabledCache();
        CategoryResponse category = CategoryResponse.builder().categoryName("Books").build();

        cache.put(List.of(category), clock.millis() - 8_000);

        verify(values).set(eq(VisibleCategoryCache.KEY), anyString(), eq(Duration.ofSeconds(22)));
    }

    @Test
    void slowDatabaseFillIsNotCachedAfterThirtySeconds() {
        VisibleCategoryCache cache = enabledCache();

        cache.put(List.of(), clock.millis() - 30_000);

        verifyNoInteractions(values);
    }

    @Test
    void getReturnsTypedCategoriesBeforeThirtySecondBoundary() throws Exception {
        VisibleCategoryCache cache = enabledCache();
        List<CategoryResponse> expected = List.of(
                CategoryResponse.builder().categoryName("Books").build());
        when(values.get(VisibleCategoryCache.KEY)).thenReturn(mapper.writeValueAsString(
                new VisibleCategoryCache.CachedCategories(clock.millis() - 29_999, expected)));

        assertTrue(cache.get(clock.millis()).orElseThrow().get(0).getCategoryName().equals("Books"));
    }

    @Test
    void getRejectsCachedEntryAtThirtySecondBoundary() throws Exception {
        VisibleCategoryCache cache = enabledCache();
        when(values.get(VisibleCategoryCache.KEY)).thenReturn(mapper.writeValueAsString(
                new VisibleCategoryCache.CachedCategories(clock.millis() - 30_000, List.of())));

        assertTrue(cache.get(clock.millis()).isEmpty());
    }

    @Test
    void redisFailureFallsBackWithoutThrowing() {
        when(redis.opsForValue()).thenThrow(new org.springframework.data.redis.RedisConnectionFailureException("Redis unavailable"));
        VisibleCategoryCache cache = new VisibleCategoryCache(redis, mapper, clock, true);

        assertTrue(cache.get(clock.millis()).isEmpty());
        cache.put(List.of(), clock.millis());
        cache.invalidate();
    }

    @Test
    void disabledCacheDoesNotCallRedis() {
        VisibleCategoryCache cache = new VisibleCategoryCache(redis, mapper, clock, false);

        assertTrue(cache.get(clock.millis()).isEmpty());
        cache.put(List.of(), clock.millis());
        cache.invalidate();

        verifyNoInteractions(redis, values);
    }
}
