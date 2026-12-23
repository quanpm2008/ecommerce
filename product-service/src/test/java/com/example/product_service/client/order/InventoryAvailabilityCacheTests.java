package com.example.product_service.client.order;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InventoryAvailabilityCacheTests {

    @Test
    void returnsCachedWithinTtlRefetchesOnExpiryAndSplitsPartialMisses() {
        MutableClock clock = new MutableClock(1_000_000L);
        InventoryAvailabilityCacheProperties props = defaultProps(true, 5_000L, 100);
        InventoryAvailabilityCache cache = new InventoryAvailabilityCache(props, clock);

        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID id3 = UUID.randomUUID();

        List<List<UUID>> calls = new ArrayList<>();
        Map<UUID, Integer> first = cache.getOrFetch(List.of(id1, id2, id1), ids -> {
            calls.add(ids);
            return Optional.of(Map.of(id1, 5, id2, 0));
        });
        assertEquals(Map.of(id1, 5, id2, 0), first);
        assertEquals(1, calls.size());
        assertEquals(List.of(id1, id2), calls.getFirst());

        // Within TTL: id1 & id2 hit cache, only id3 goes to upstream.
        clock.advanceMillis(3_000L);
        Map<UUID, Integer> partial = cache.getOrFetch(List.of(id1, id2, id3), ids -> {
            calls.add(ids);
            return Optional.of(Map.of(id3, 12));
        });
        assertEquals(Map.of(id1, 5, id2, 0, id3, 12), partial);
        assertEquals(2, calls.size());
        assertEquals(List.of(id3), calls.get(1));

        // Full hit -> 0 upstream calls.
        clock.advanceMillis(1_000L);
        Map<UUID, Integer> allCached = cache.getOrFetch(List.of(id1, id2), ids -> {
            calls.add(ids);
            return Optional.of(Map.of());
        });
        assertEquals(Map.of(id1, 5, id2, 0), allCached);
        assertEquals(2, calls.size());

        // Advance past id1/id2 5000ms TTL while id3 (stored at +3000ms) is still valid at +5500ms.
        clock.advanceMillis(1_500L);
        Map<UUID, Integer> expired12 = cache.getOrFetch(List.of(id1, id2, id3), ids -> {
            calls.add(ids);
            return Optional.of(Map.of(id1, 8, id2, 1));
        });
        assertEquals(Map.of(id1, 8, id2, 1, id3, 12), expired12);
        assertEquals(3, calls.size());
        assertEquals(List.of(id1, id2), calls.get(2));
        assertTrue(cache.stats().hits() >= 5);
    }

    @Test
    void bypassesCacheWhenDisabledAndNeverCachesUpstreamFailure() {
        MutableClock clock = new MutableClock(10_000L);
        UUID id = UUID.randomUUID();

        InventoryAvailabilityCache disabled = new InventoryAvailabilityCache(defaultProps(false, 5_000L, 100), clock);
        AtomicInteger upstreamCalls = new AtomicInteger();
        disabled.getOrFetch(List.of(id), ids -> {
            upstreamCalls.incrementAndGet();
            return Optional.of(Map.of(id, 4));
        });
        disabled.getOrFetch(List.of(id), ids -> {
            upstreamCalls.incrementAndGet();
            return Optional.of(Map.of(id, 3));
        });
        assertEquals(2, upstreamCalls.get());
        assertEquals(2, disabled.stats().bypassed());

        InventoryAvailabilityCache enabled = new InventoryAvailabilityCache(defaultProps(true, 5_000L, 100), clock);
        Map<UUID, Integer> failed = enabled.getOrFetch(List.of(id), ids -> Optional.empty());
        assertTrue(failed.isEmpty());
        assertEquals(0, enabled.stats().size());

        Map<UUID, Integer> recovered = enabled.getOrFetch(List.of(id), ids -> Optional.of(Map.of(id, 9)));
        assertEquals(Map.of(id, 9), recovered);
        assertEquals(1, enabled.stats().size());
    }

    @Test
    void coalescesConcurrentMissesIntoSingleUpstreamCallAndCapsMaxEntries() throws Exception {
        MutableClock clock = new MutableClock(20_000L);
        InventoryAvailabilityCache cache = new InventoryAvailabilityCache(defaultProps(true, 5_000L, 3), clock);

        UUID hotId = UUID.randomUUID();
        AtomicInteger upstreamCalls = new AtomicInteger();
        CountDownLatch fetcherEntered = new CountDownLatch(1);
        CountDownLatch releaseFetcher = new CountDownLatch(1);

        int callers = 25;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            CountDownLatch ready = new CountDownLatch(callers);
            List<Future<Map<UUID, Integer>>> futures = new ArrayList<>();
            Callable<Map<UUID, Integer>> task = () -> {
                ready.countDown();
                ready.await(3, TimeUnit.SECONDS);
                return cache.getOrFetch(List.of(hotId), ids -> {
                    upstreamCalls.incrementAndGet();
                    fetcherEntered.countDown();
                    try {
                        releaseFetcher.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Optional.of(Map.of(hotId, 17));
                });
            };
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(task));
            }
            assertTrue(fetcherEntered.await(3, TimeUnit.SECONDS));
            Thread.sleep(50L);
            releaseFetcher.countDown();

            for (Future<Map<UUID, Integer>> f : futures) {
                assertEquals(Map.of(hotId, 17), f.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, upstreamCalls.get());
        assertEquals(1L, cache.stats().misses());
        assertTrue(cache.stats().coalesced() + cache.stats().hits() >= callers - 1);

        // Max entries = 3 bounded eviction check
        for (int i = 0; i < 4; i++) {
            clock.advanceMillis(100L);
            UUID extra = UUID.randomUUID();
            cache.getOrFetch(List.of(extra), ids -> Optional.of(Map.of(extra, 1)));
        }
        assertTrue(cache.stats().size() <= 3);
        assertTrue(cache.stats().evictions() >= 1);
    }

    private static InventoryAvailabilityCacheProperties defaultProps(boolean enabled, long ttlMs, int maxEntries) {
        InventoryAvailabilityCacheProperties props = new InventoryAvailabilityCacheProperties();
        props.setEnabled(enabled);
        props.setTtlMs(ttlMs);
        props.setMaxEntries(maxEntries);
        props.setIncludeDetail(false);
        return props;
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
