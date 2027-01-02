package fun.bm.mili.nexus.compute;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TTL/LRU 缓存与计算缓存键语义测试。
 */
class TtlLruCacheTest {

    @Test
    void hitAndMissAccounting() {
        final TtlLruCache<String, String> cache = new TtlLruCache<>(4, 60_000L);
        assertNull(cache.get("missing"));
        cache.put("a", "1");
        assertEquals("1", cache.get("a"));
        assertEquals("1", cache.get("a"));

        final TtlLruCache.Stats stats = cache.stats();
        assertEquals(2, stats.hits());
        assertEquals(1, stats.misses());
        assertEquals(1, stats.puts());
        assertEquals(1, stats.size());
    }

    @Test
    void expiresEntriesAfterTtl() throws InterruptedException {
        final TtlLruCache<String, String> cache = new TtlLruCache<>(4, 30L);
        cache.put("a", "1");
        assertEquals("1", cache.get("a"));
        Thread.sleep(70L);

        assertNull(cache.get("a"), "expired entry must not be served");
        final TtlLruCache.Stats stats = cache.stats();
        assertTrue(stats.expirations() >= 1, "expiration must be counted");
        assertEquals(0, cache.size());
    }

    @Test
    void evictsLeastRecentlyUsedBeyondCapacity() {
        final TtlLruCache<String, String> cache = new TtlLruCache<>(2, 60_000L);
        cache.put("a", "1");
        cache.put("b", "2");
        assertEquals("1", cache.get("a")); // a 变为最近使用
        cache.put("c", "3");               // 触发 LRU 淘汰 b

        assertEquals("1", cache.get("a"));
        assertNull(cache.get("b"));
        assertEquals("3", cache.get("c"));
        assertEquals(1, cache.stats().evictions());
    }

    @Test
    void purgeExpiredRemovesMultipleEntries() throws InterruptedException {
        final TtlLruCache<String, String> cache = new TtlLruCache<>(8, 25L);
        cache.put("a", "1");
        cache.put("b", "2");
        cache.put("c", "3");
        Thread.sleep(60L);

        assertEquals(3, cache.purgeExpired());
        assertEquals(0, cache.size());
        assertTrue(cache.stats().purges() >= 1);
    }

    @Test
    void removeAndClearAreIdempotent() {
        final TtlLruCache<String, String> cache = new TtlLruCache<>(4, 60_000L);
        cache.put("a", "1");
        assertEquals("1", cache.remove("a"));
        assertNull(cache.remove("a"));
        cache.put("b", "2");
        cache.clear();
        assertEquals(0, cache.size());
        cache.clear();
    }

    @Test
    void rejectsInvalidConfigurationAndArguments() {
        assertThrows(IllegalArgumentException.class, () -> new TtlLruCache<String, String>(0, 10L));
        assertThrows(IllegalArgumentException.class, () -> new TtlLruCache<String, String>(4, 0L));
        final TtlLruCache<String, String> cache = new TtlLruCache<>(2, 10L);
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "v"));
        assertThrows(IllegalArgumentException.class, () -> cache.put("k", null));
    }

    @Test
    void cacheKeyDomainsIsolatePlayers() {
        assertEquals("global", CacheKey.globalDomain());
        final UUID alice = UUID.randomUUID();
        final UUID bob = UUID.randomUUID();
        assertEquals(CacheKey.personalDomain(alice), CacheKey.personalDomain(alice));
        assertNotEquals(CacheKey.personalDomain(alice), CacheKey.personalDomain(bob));
        assertTrue(CacheKey.personalDomain(alice).startsWith("player:"));
    }

    @Test
    void cacheKeyIsFullFiveTuple() {
        final CacheKey base = new CacheKey("nexus.compute.sha256-hex", 1, "deadbeef", 7L, "global");
        assertEquals(base, new CacheKey("nexus.compute.sha256-hex", 1, "deadbeef", 7L, "global"));
        assertNotEquals(base, new CacheKey("other.task", 1, "deadbeef", 7L, "global"));
        assertNotEquals(base, new CacheKey("nexus.compute.sha256-hex", 2, "deadbeef", 7L, "global"));
        assertNotEquals(base, new CacheKey("nexus.compute.sha256-hex", 1, "cafebabe", 7L, "global"));
        assertNotEquals(base, new CacheKey("nexus.compute.sha256-hex", 1, "deadbeef", 8L, "global"));
        assertNotEquals(base, new CacheKey("nexus.compute.sha256-hex", 1, "deadbeef", 7L, "player:" + UUID.randomUUID()));
    }

    @Test
    void cacheKeyValidatesComponents() {
        assertThrows(NullPointerException.class, () -> new CacheKey(null, 1, "h", 1L, "global"));
        assertThrows(IllegalArgumentException.class, () -> new CacheKey("t", 0, "h", 1L, "global"));
        assertThrows(IllegalArgumentException.class, () -> new CacheKey("t", 1, "h", -1L, "global"));
    }
}
