package fun.bm.mili.api.internal;

import fun.bm.mili.api.BlockScheduler;
import fun.bm.mili.api.content.ContentTickRegistry;
import fun.bm.mili.content.ContentTickEngine;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * 公共调度 API 表面回归测试。
 *
 * <p>守护契约中两条最短路径：{@code Mili.scheduler().forChunk(world,cx,cz)} 可用且
 * 拒绝空世界；{@code Mili.scheduler().contentTicking()} 必须返回服务端引擎单例，
 * 而不是静默的 NOOP。</p>
 */
class PublicSchedulerAdapterApiTest {

    private final MiliScheduler internal = mock(MiliScheduler.class);
    private final PublicSchedulerAdapter adapter = new PublicSchedulerAdapter(this.internal);

    @Test
    void forChunkRejectsNullWorld() {
        assertThrows(NullPointerException.class,
                () -> this.adapter.forChunk(null, 0, 0),
                "区块调度句柄不得接受空世界");
    }

    @Test
    void forChunkReturnsUsableHandle() {
        final World world = mock(World.class);
        final BlockScheduler handle = this.adapter.forChunk(world, -1, 2);

        assertNotNull(handle);
    }

    @Test
    void contentTickingExposesServerEngineSingleton() {
        final ContentTickRegistry registry = this.adapter.contentTicking();

        assertSame(ContentTickEngine.getInstance(), registry,
                "插件侧内容时间刻入口必须是服务端引擎单例");
    }
}
