package fun.bm.mili.lmili.api.identity;

import fun.bm.mili.lmili.api.identity.conflict.ConflictReason;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V2 §11: 100 threads racing to register the same id must produce exactly
 * one ACTIVE registration; the rest must be detected as conflicts.
 *
 * V2 §33: two duplicate-id plugins must not crash the server; the conflict
 * handling must be correct under load.
 */
class PluginIdentityManagerConcurrencyTest {

    @Test
    void hundredThreadsRegisteringSameIdProduceOneActiveAndConflicts() throws Exception {
        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        final int threadCount = 100;
        final ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger acceptCount = new AtomicInteger();
        final List<Future<PluginIdentity>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threadCount; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    final PluginIdentity incoming = PluginIdentity.of(
                            PluginId.parse("xucy.mili"),
                            "xucy.mili", "1.0.0", "xucy",
                            PluginType.PLUGIN, java.util.Optional.empty(),
                            "lmili.json", null);
                    final PluginIdentity result = mgr.register(incoming);
                    if (result == incoming) {
                        acceptCount.incrementAndGet();
                    }
                    return result;
                }));
            }
            start.countDown();

            for (final Future<PluginIdentity> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // Mili start - fix: 同版本并发注册按 PluginIdentityManager#register 契约执行 ——
        // 首个到达者成为 slot 属主，其余调用返回「已存在的那条身份」（而不是各自的新对象）。
        // 旧测试断言的「每个调用都返回自己的身份」正是被修掉的 bug 来源：旧实现每次
        // register 都用 lmili.json 解析产物整条替换 slot，把运行期 ACTIVE 打回 DISCOVERED。
        // 现在守护的不变量：恰好一个属主、零冲突、slot 唯一，且所有返回值都是同一条身份。
        assertEquals(1, acceptCount.get(),
                "同版本并发注册应恰好产生一个属主（其余调用返回已存在身份）");
        assertEquals(0, mgr.getConflicts(PluginId.parse("xucy.mili")).size(),
                "no conflict should be produced for same-version races");
        assertEquals(1, mgr.size());

        final java.util.Set<PluginIdentity> distinct = new java.util.HashSet<>();
        for (final Future<PluginIdentity> f : futures) {
            try {
                final PluginIdentity r = f.get(10, TimeUnit.SECONDS);
                assertEquals("xucy.mili", r.id().value());
                assertEquals("1.0.0", r.version());
                distinct.add(r);
            } catch (final java.util.concurrent.ExecutionException e) {
                fail("同版本并发注册不应抛异常", e);
            }
        }
        assertEquals(1, distinct.size(), "所有调用返回的应是同一条已注册身份");

        // Repeated registration with DIFFERENT versions must produce conflicts.
        for (int i = 0; i < 50; i++) {
            mgr.register(PluginIdentity.of(
                    PluginId.parse("xucy.mili"),
                    "xucy.mili", "2." + i + ".0", "xucy",
                    PluginType.PLUGIN, java.util.Optional.empty(),
                    "lmili.json", null));
        }
        assertEquals(50, mgr.getConflicts(PluginId.parse("xucy.mili")).size());
        mgr.getConflicts(PluginId.parse("xucy.mili"))
                .forEach(c -> assertEquals(ConflictReason.DUPLICATE_ID, c.reason()));
    }

    @Test
    void duplicateIdsDoNotCrashServer() {
        // V2 §33: "Two plugins with same id must not cause the server to crash."
        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        assertDoesNotThrow(() -> {
            mgr.register(makeIdentity("xucy.mili", "1.0.0"));
            mgr.register(makeIdentity("xucy.mili", "1.0.0"));   // same version → hot-reload
            mgr.register(makeIdentity("xucy.mili", "2.0.0"));   // diff version → conflict (1.0→2.0)
            mgr.register(makeIdentity("xucy.mili", "3.0.0"));   // diff version → conflict (1.0→3.0)
        });
        assertEquals(1, mgr.size());
        // Conflicts for version transitions: 1.0→2.0 and 1.0→3.0 (current stays at 1.0.0 after conflicts)
        assertEquals(2, mgr.getConflicts(PluginId.parse("xucy.mili")).size());
    }

    @Test
    void getAllNeverThrowsUnderConcurrentMutation() throws Exception {
        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        final int writers = 16;
        final int readers = 16;
        final int ops = 200;
        final ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
        final CountDownLatch start = new CountDownLatch(1);

        try {
            final List<Future<?>> fs = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                fs.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < ops; i++) {
                        mgr.register(makeIdentity("w." + Thread.currentThread().getId()
                                + "." + i, "1.0.0"));
                    }
                    return null;
                }));
            }
            for (int r = 0; r < readers; r++) {
                fs.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < ops; i++) {
                        final var snapshot = mgr.getAll();
                        // Defensive copy must not throw.
                        assertNotNull(snapshot);
                        final Optional<PluginIdentity> any =
                                mgr.find(PluginId.parse("w.1.1"));
                        // any may or may not be present; just don't crash.
                        any.ifPresent(id -> assertNotNull(id.id()));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (final Future<?> f : fs) f.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private static PluginIdentity makeIdentity(final String id, final String version) {
        final PluginId pid = PluginId.parse(id);
        return PluginIdentity.of(pid, pid.value(), version, pid.publisher(),
                PluginType.PLUGIN, java.util.Optional.empty(), "lmili.json", null);
    }
}