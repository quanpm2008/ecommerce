package com.example.product_service.client.order;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Bounded short-TTL in-memory cache per {@code productId} with batch partial-miss resolution,
 * per-ID single-flight coalescing, and no negative caching on upstream errors.
 */
@Component
@EnableConfigurationProperties(InventoryAvailabilityCacheProperties.class)
public class InventoryAvailabilityCache {

    private static final long MIN_COALESCE_WAIT_MS = 5_000L;

    private final InventoryAvailabilityCacheProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, CacheEntry> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<Optional<Integer>>> inFlight = new ConcurrentHashMap<>();
    private final ReentrantLock evictionLock = new ReentrantLock();

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong coalesced = new AtomicLong();
    private final AtomicLong bypassed = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();

    @Autowired
    public InventoryAvailabilityCache(InventoryAvailabilityCacheProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public InventoryAvailabilityCache(InventoryAvailabilityCacheProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Map<UUID, Integer> getOrFetch(
            List<UUID> productIds,
            Function<List<UUID>, Optional<Map<UUID, Integer>>> batchFetcher) {
        Objects.requireNonNull(batchFetcher, "batchFetcher");
        List<UUID> uniqueIds = deduplicate(productIds);
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!isActive()) {
            bypassed.incrementAndGet();
            return batchFetcher.apply(uniqueIds).orElse(Collections.emptyMap());
        }

        long nowMillis = clock.millis();
        Map<UUID, Integer> result = new LinkedHashMap<>();
        List<UUID> unresolved = new ArrayList<>();
        for (UUID id : uniqueIds) {
            Integer cached = readValid(id, nowMillis);
            if (cached != null) {
                result.put(id, cached);
                hits.incrementAndGet();
            } else {
                unresolved.add(id);
            }
        }
        if (unresolved.isEmpty()) {
            return Collections.unmodifiableMap(result);
        }

        List<UUID> toFetch = new ArrayList<>();
        Map<UUID, CompletableFuture<Optional<Integer>>> owned = new LinkedHashMap<>();
        Map<UUID, CompletableFuture<Optional<Integer>>> joined = new LinkedHashMap<>();

        for (UUID id : unresolved) {
            while (true) {
                Integer cached = readValid(id, clock.millis());
                if (cached != null) {
                    result.put(id, cached);
                    hits.incrementAndGet();
                    break;
                }
                CompletableFuture<Optional<Integer>> created = new CompletableFuture<>();
                CompletableFuture<Optional<Integer>> existing = inFlight.putIfAbsent(id, created);
                if (existing == null) {
                    owned.put(id, created);
                    toFetch.add(id);
                    misses.incrementAndGet();
                    break;
                }
                if (!existing.isDone()) {
                    joined.put(id, existing);
                    coalesced.incrementAndGet();
                    break;
                }
            }
        }

        if (!toFetch.isEmpty()) {
            fetchAndComplete(toFetch, owned, batchFetcher, result);
        }

        long waitBudgetMs = Math.max(properties.getTtlMs(), MIN_COALESCE_WAIT_MS);
        for (Map.Entry<UUID, CompletableFuture<Optional<Integer>>> pending : joined.entrySet()) {
            try {
                Optional<Integer> value = pending.getValue().get(waitBudgetMs, TimeUnit.MILLISECONDS);
                if (value != null && value.isPresent()) {
                    result.put(pending.getKey(), value.get());
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                // Fail-open per downstream availability semantics: keep card enrichment resilient.
            }
        }

        return Collections.unmodifiableMap(result);
    }

    public boolean isDetailCacheEnabled() {
        return isActive() && properties.isIncludeDetail();
    }

    public void invalidate(UUID productId) {
        if (productId != null) {
            entries.remove(productId);
        }
    }

    public void invalidateAll() {
        entries.clear();
    }

    public CacheStats stats() {
        return new CacheStats(
                hits.get(),
                misses.get(),
                coalesced.get(),
                bypassed.get(),
                evictions.get(),
                entries.size());
    }

    private void fetchAndComplete(
            List<UUID> toFetch,
            Map<UUID, CompletableFuture<Optional<Integer>>> owned,
            Function<List<UUID>, Optional<Map<UUID, Integer>>> batchFetcher,
            Map<UUID, Integer> result) {
        try {
            Optional<Map<UUID, Integer>> fetchedOpt = batchFetcher.apply(Collections.unmodifiableList(toFetch));
            if (fetchedOpt != null && fetchedOpt.isPresent()) {
                Map<UUID, Integer> fetched = fetchedOpt.get();
                long writeNow = clock.millis();
                long expiresAt = writeNow + properties.getTtlMs();
                pruneIfNeeded(writeNow, toFetch.size());

                for (UUID id : toFetch) {
                    if (fetched.containsKey(id) && fetched.get(id) != null) {
                        int qty = Math.max(0, fetched.get(id));
                        entries.put(id, new CacheEntry(qty, expiresAt));
                        result.put(id, qty);
                        owned.get(id).complete(Optional.of(qty));
                    } else {
                        owned.get(id).complete(Optional.empty());
                    }
                }
            }
        } finally {
            owned.forEach((id, future) -> {
                inFlight.remove(id, future);
                future.complete(Optional.empty());
            });
        }
    }

    private Integer readValid(UUID id, long nowMillis) {
        CacheEntry entry = entries.get(id);
        if (entry == null) {
            return null;
        }
        if (nowMillis >= entry.expiresAtMillis()) {
            entries.remove(id, entry);
            return null;
        }
        return entry.quantity();
    }

    private void pruneIfNeeded(long nowMillis, int incomingCount) {
        int maxEntries = properties.getMaxEntries();
        if (entries.size() + incomingCount <= maxEntries) {
            return;
        }
        if (!evictionLock.tryLock()) {
            return;
        }
        try {
            entries.entrySet().removeIf(e -> nowMillis >= e.getValue().expiresAtMillis());
            int targetSize = Math.max(0, maxEntries - incomingCount);
            if (entries.size() > targetSize) {
                int toRemove = entries.size() - targetSize;
                List<Map.Entry<UUID, CacheEntry>> oldestFirst = entries.entrySet().stream()
                        .sorted(Comparator.comparingLong(e -> e.getValue().expiresAtMillis()))
                        .limit(toRemove)
                        .toList();
                for (Map.Entry<UUID, CacheEntry> victim : oldestFirst) {
                    if (entries.remove(victim.getKey(), victim.getValue())) {
                        evictions.incrementAndGet();
                    }
                }
            }
        } finally {
            evictionLock.unlock();
        }
    }

    private boolean isActive() {
        return properties.isEnabled() && properties.getTtlMs() > 0 && properties.getMaxEntries() > 0;
    }

    private static List<UUID> deduplicate(List<UUID> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Collections.emptyList();
        }
        return productIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    private record CacheEntry(int quantity, long expiresAtMillis) {
    }

    public record CacheStats(long hits, long misses, long coalesced, long bypassed, long evictions, int size) {
    }
}
