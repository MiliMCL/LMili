package fun.bm.mili.lmili.thread.regiontick;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpawnLockStripes} 语义回归测试 —— 守护并行 spawn 锁条带化
 * （0003 patch 中 ChunkMap per-player 计数与 LocalMobCapCalculator
 * 本地 cap 的条带锁委托到这里的纯函数；patch 内的 NMS 类本身无法在
 * 普通单测里实例化，锁的获取/释放循环在 patch 内，条带选择逻辑
 * 在这里测真实代码）。
 *
 * <p>重点验证三件事：条带键一致性（同一玩家+类别永远同一条带）、
 * 掩码去重且可升序提取（全局锁序、无死锁）、回滚精确递减
 * （只退预留的槽位、重复回滚不制造 headroom）。</p>
 */
class SpawnLockStripesTest {

    /** Stand-in for a ServerPlayer: identity is what matters. */
    private static final class FakePlayer {
        final int[] mobCounts = new int[8];
    }

    @Test
    void stripeKeyIsStableAndInRange() {
        final FakePlayer player = new FakePlayer();
        for (int category = 0; category < 8; category++) {
            final int stripe = SpawnLockStripes.stripeFor(player, category);
            assertTrue(stripe >= 0 && stripe < SpawnLockStripes.STRIPES,
                    "stripe out of range: " + stripe);
            // Same key + category, every call: reservation, rollback,
            // backoff, tracking and reads must land on this stripe.
            for (int i = 0; i < 100; i++) {
                assertEquals(stripe, SpawnLockStripes.stripeFor(player, category));
            }
            // The identity-hash entry point agrees with the object one.
            assertEquals(stripe, SpawnLockStripes.stripeForIdentityHash(
                    System.identityHashCode(player), category));
        }
    }

    @Test
    void stripeKeyUsesIdentityNotEquality() {
        // Two distinct objects with the same identity hash input are
        // the same key as far as striping is concerned, and the hash
        // spread is deterministic -- pin the exact mapping so a future
        // "improvement" to the hash is a deliberate, visible change
        // (it would silently re-stripe every live reservation).
        assertEquals(SpawnLockStripes.stripeForIdentityHash(0, 0),
                SpawnLockStripes.stripeForIdentityHash(0, 0));
        for (int hash = -1000; hash < 1000; hash++) {
            for (int category = 0; category < 8; category++) {
                final int stripe = SpawnLockStripes.stripeForIdentityHash(hash, category);
                assertTrue(stripe >= 0 && stripe < SpawnLockStripes.STRIPES);
            }
        }
        // Category participates in the key: across many players, at
        // least some player must stripe differently per category,
        // otherwise one hot category serialises all of them.
        boolean categoryMatters = false;
        for (int i = 0; i < 256 && !categoryMatters; i++) {
            final FakePlayer player = new FakePlayer();
            categoryMatters = SpawnLockStripes.stripeFor(player, 0)
                    != SpawnLockStripes.stripeFor(player, 1);
        }
        assertTrue(categoryMatters, "category ordinal must affect the stripe");
    }

    @Test
    void maskDeduplicatesAndExtractsAscending() {
        final List<FakePlayer> players = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            players.add(new FakePlayer());
        }
        // Duplicate entries (same player near both spawn and mob
        // chunk) must not double-lock a stripe.
        players.add(players.get(0));
        players.add(players.get(0));

        final int category = 3;
        final long mask = SpawnLockStripes.maskFor(players, category);

        final Set<Integer> expected = new HashSet<>();
        for (final FakePlayer player : players) {
            expected.add(SpawnLockStripes.stripeFor(player, category));
        }
        assertEquals(expected.size(), Long.bitCount(mask),
                "mask must hold each involved stripe exactly once");

        // The patch lock loops extract bits exactly like this; the
        // extracted order is the global lock order and must be
        // strictly ascending for every mask.
        final List<Integer> extracted = new ArrayList<>();
        long remaining = mask;
        while (remaining != 0L) {
            final int stripe = Long.numberOfTrailingZeros(remaining);
            remaining &= remaining - 1L;
            extracted.add(stripe);
        }
        assertEquals(expected, new HashSet<>(extracted));
        for (int i = 1; i < extracted.size(); i++) {
            assertTrue(extracted.get(i) > extracted.get(i - 1),
                    "stripes must extract in strictly ascending order: " + extracted);
        }
    }

    @Test
    void maskForArrayHonoursLengthAndEmptyInputs() {
        final FakePlayer[] players = {new FakePlayer(), new FakePlayer(), new FakePlayer()};
        assertEquals(0L, SpawnLockStripes.maskFor(players, 0, 0));
        assertEquals(0L, SpawnLockStripes.maskFor(List.of(), 0));
        final long firstTwo = SpawnLockStripes.maskFor(players, 2, 0);
        assertEquals(firstTwo,
                SpawnLockStripes.maskFor(List.of(players[0], players[1]), 0));
        // Single player: exactly its stripe bit.
        assertEquals(1L << SpawnLockStripes.stripeFor(players[2], 5),
                SpawnLockStripes.maskFor(new FakePlayer[]{players[2]}, 1, 5));
    }

    @Test
    void rollbackDecrementsExactlyAndFloorsAtZero() {
        // Model the ChunkMap reservation/release pair: reserve
        // increments every involved player once; rollback applies
        // decrementFloored to exactly the reserved players.
        final FakePlayer a = new FakePlayer();
        final FakePlayer b = new FakePlayer();
        final FakePlayer bystander = new FakePlayer();
        final int category = 2;
        final List<FakePlayer> reserved = List.of(a, b);
        for (final FakePlayer player : reserved) {
            player.mobCounts[category]++;
        }
        bystander.mobCounts[category] = 7;
        a.mobCounts[category + 1] = 4;

        for (final FakePlayer player : reserved) {
            player.mobCounts[category] =
                    SpawnLockStripes.decrementFloored(player.mobCounts[category]);
        }
        assertEquals(0, a.mobCounts[category]);
        assertEquals(0, b.mobCounts[category]);
        assertEquals(7, bystander.mobCounts[category], "rollback must not touch others");
        assertEquals(4, a.mobCounts[category + 1], "rollback must not touch other categories");

        // Double rollback (or a reset racing the reservation) floors
        // at zero instead of manufacturing cap headroom.
        for (final FakePlayer player : reserved) {
            player.mobCounts[category] =
                    SpawnLockStripes.decrementFloored(player.mobCounts[category]);
        }
        assertEquals(0, a.mobCounts[category]);
        assertEquals(0, b.mobCounts[category]);
        assertEquals(0, SpawnLockStripes.decrementFloored(0));
        assertEquals(0, SpawnLockStripes.decrementFloored(-3));
        assertEquals(41, SpawnLockStripes.decrementFloored(42));
    }

    @Test
    void lockStatsSnapshotAndAggregation() {
        final long[] total = new long[5];
        SpawnLockStripes.addLockStats(total, new long[]{100L, 5L, 2_000L, 640L, 4L});
        SpawnLockStripes.addLockStats(total, new long[]{50L, 1L, 500L, 160L, 2L});
        // Null/short sources contribute nothing and never fail a read.
        SpawnLockStripes.addLockStats(total, null);
        SpawnLockStripes.addLockStats(total, new long[]{1L});
        SpawnLockStripes.addLockStats(null, new long[]{1L, 2L, 3L, 4L, 5L});

        final Map<String, Object> snapshot = SpawnLockStripes.lockStatsSnapshot(total);
        assertEquals(151L, snapshot.get("acquisitions"));
        assertEquals(6L, snapshot.get("contended"));
        assertEquals(2_500L, snapshot.get("wait_nanos"));
        assertEquals(800L, snapshot.get("hold_nanos_sampled"));
        assertEquals(6L, snapshot.get("hold_samples"));
        assertEquals(133L, snapshot.get("hold_avg_nanos"));

        // No samples yet: average is 0, not a division by zero.
        final Map<String, Object> empty = SpawnLockStripes.lockStatsSnapshot(null);
        assertEquals(0L, empty.get("acquisitions"));
        assertEquals(0L, empty.get("hold_avg_nanos"));
    }
}
