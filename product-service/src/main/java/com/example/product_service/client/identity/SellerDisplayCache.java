package com.example.product_service.client.identity;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Short-lived Redis cache for public catalog-card seller names; never caches G-06 eligibility. */
@Slf4j
@Component
public class SellerDisplayCache {

    static final String KEY_PREFIX = "ecommerce:product:seller-display:v1:";
    static final Duration MAX_AGE = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;
    private final IdentityClientAdapter identityClientAdapter;
    private final boolean enabled;

    public SellerDisplayCache(
            StringRedisTemplate redis,
            IdentityClientAdapter identityClientAdapter,
            @Value("${cache.redis.enabled:false}") boolean enabled) {
        this.redis = redis;
        this.identityClientAdapter = identityClientAdapter;
        this.enabled = enabled;
    }

    public Map<UUID, String> getPublicCardSellerNames(List<UUID> sellerIds) {
        if (sellerIds == null || sellerIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<UUID> ids = sellerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!enabled) {
            return identityClientAdapter.getSellerNames(ids);
        }

        Map<UUID, String> names = new LinkedHashMap<>();
        try {
            List<String> keys = ids.stream().map(SellerDisplayCache::key).toList();
            List<String> values = redis.opsForValue().multiGet(keys);
            if (values != null) {
                for (int i = 0; i < Math.min(ids.size(), values.size()); i++) {
                    if (values.get(i) != null) {
                        names.put(ids.get(i), values.get(i));
                    }
                }
            }
        } catch (DataAccessException exception) {
            log.debug("Seller display cache read unavailable; using Identity", exception);
        }

        List<UUID> missingIds = ids.stream().filter(id -> !names.containsKey(id)).toList();
        if (missingIds.isEmpty()) {
            return names;
        }
        Map<UUID, String> fetched = identityClientAdapter.getSellerNames(missingIds);
        names.putAll(fetched);
        if (!fetched.isEmpty()) {
            fetched.forEach((id, name) -> {
                try {
                    redis.opsForValue().set(key(id), name, MAX_AGE);
                } catch (DataAccessException exception) {
                    log.debug("Seller display cache write unavailable; returning Identity data", exception);
                }
            });
        }
        return names;
    }

    private static String key(UUID sellerId) {
        return KEY_PREFIX + sellerId;
    }
}
