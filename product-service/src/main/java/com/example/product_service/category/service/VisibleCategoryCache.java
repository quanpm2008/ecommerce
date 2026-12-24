package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import tools.jackson.core.JacksonException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Component
public class VisibleCategoryCache {

    static final String KEY = "ecommerce:product:categories:v1";
    static final Duration MAX_AGE = Duration.ofSeconds(30);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final boolean enabled;

    @Autowired
    public VisibleCategoryCache(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            @Value("${cache.redis.enabled:false}") boolean enabled) {
        this(redis, objectMapper, Clock.systemUTC(), enabled);
    }

    VisibleCategoryCache(StringRedisTemplate redis, ObjectMapper objectMapper, Clock clock, boolean enabled) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.enabled = enabled;
    }

    public Optional<List<CategoryResponse>> get(long readStartedAtMillis) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            String cached = redis.opsForValue().get(KEY);
            if (cached == null) {
                return Optional.empty();
            }
            CachedCategories entry = objectMapper.readValue(cached, CachedCategories.class);
            if (entry == null || entry.readStartedAtMillis() > readStartedAtMillis
                    || clock.millis() - entry.readStartedAtMillis() >= MAX_AGE.toMillis()) {
                return Optional.empty();
            }
            return Optional.ofNullable(entry.categories());
        } catch (DataAccessException | JacksonException exception) {
            return Optional.empty();
        }
    }

    public void put(List<CategoryResponse> categories, long readStartedAtMillis) {
        if (!enabled) {
            return;
        }
        long remainingMillis = MAX_AGE.toMillis() - (clock.millis() - readStartedAtMillis);
        if (remainingMillis <= 0) {
            return;
        }
        try {
            String serialized = objectMapper.writeValueAsString(new CachedCategories(readStartedAtMillis, categories));
            redis.opsForValue().set(KEY, serialized, Duration.ofMillis(remainingMillis));
        } catch (DataAccessException | JacksonException ignored) {
            // Cache failures must not affect the database-backed public response.
        }
    }

    public void invalidate() {
        if (!enabled) {
            return;
        }
        try {
            redis.delete(KEY);
        } catch (DataAccessException ignored) {
            // The bounded TTL remains the fallback when Redis is unavailable.
        }
    }

    record CachedCategories(long readStartedAtMillis, List<CategoryResponse> categories) {}
}
