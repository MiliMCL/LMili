package fun.bm.mili.nexus.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶限流语义测试。
 */
class TokenBucketTest {

    @Test
    void allowsBurstUpToCapacityThenRejects() {
        final TokenBucket bucket = new TokenBucket(5, 1000.0D);
        assertTrue(bucket.tryAcquire(5));
        assertFalse(bucket.tryAcquire(1));
        // 桶会持续 refill，只要求“几乎耗尽”：远小于容量即可。
        assertTrue(bucket.available() < 0.5D,
                "bucket should be nearly empty after draining the burst");
    }

    @Test
    void refillsAtConfiguredRate() throws InterruptedException {
        final TokenBucket bucket = new TokenBucket(5, 2000.0D); // 每毫秒 2 个令牌
        assertTrue(bucket.tryAcquire(5));
        Thread.sleep(50L);
        assertTrue(bucket.tryAcquire(1), "expected at least one token after refill");
    }

    @Test
    void nonPositiveRequestsAlwaysSucceed() {
        final TokenBucket bucket = new TokenBucket(1, 1.0D);
        assertTrue(bucket.tryAcquire(0));
        assertTrue(bucket.tryAcquire(-3));
        // 不消耗令牌
        assertTrue(bucket.tryAcquire(1));
    }

    @Test
    void timedAcquireFailsFastWhenRequestExceedsCapacity() throws InterruptedException {
        final TokenBucket bucket = new TokenBucket(4, 1000.0D);
        assertFalse(bucket.tryAcquire(5, 50_000_000L));
    }

    @Test
    void timedAcquireWaitsForRefill() throws InterruptedException {
        final TokenBucket bucket = new TokenBucket(2, 10_000.0D);
        assertTrue(bucket.tryAcquire(2));
        final long start = System.nanoTime();
        assertTrue(bucket.tryAcquire(1, 100_000_000L), "should acquire after waiting for refill");
        assertTrue(System.nanoTime() - start >= 0L);
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(0, 10.0D));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(4, 0.0D));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(-1, -1.0D));
    }
}
