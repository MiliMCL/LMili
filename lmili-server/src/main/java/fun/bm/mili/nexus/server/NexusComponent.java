package fun.bm.mili.nexus.server;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.coordinator.CoordinatorContext;
import fun.bm.mili.lmili.coordinator.HubTaskScheduler;
import fun.bm.mili.lmili.coordinator.MiliComponent;
import org.slf4j.Logger;

import java.util.Set;

/**
 * Nexus 协调器组件 —— 把会话管理器挂进 LMili 统一生命周期。
 *
 * <p>依赖 {@code tasks}（HubTaskScheduler）：计算任务与看门狗走该设施，
 * 不触碰 Bukkit 调度器。停止顺序由协调器保证（被依赖者后停）。
 */
public final class NexusComponent implements MiliComponent {

    /** 能力标识：Nexus 管理器实例。 */
    public static final String CAP_NEXUS = "nexus";

    private static final Logger LOGGER = LogUtils.getLogger();

    private final NexusManager manager = new NexusManager();

    /**
     * Nexus 专用调度器（Mili start - fix）。
     *
     * <p>改造前 Nexus 的计算任务/看门狗/清理器与 LagRemover、NetworkOptimizer、reaper
     * 共用同一条单线程 {@code HubTaskScheduler}：任一慢任务都会阻塞其余组件（互相污染）。
     * 现在 Nexus 持有独立实例，与公共 hub 隔离；关闭时先停会话再停调度器。</p>
     */
    private HubTaskScheduler computeScheduler;

    @Override
    public String id() {
        return "nexus";
    }

    @Override
    public Set<String> dependencies() {
        return Set.of("tasks");
    }

    /** {@link #requires()} 的能力标识；与 coordinator 包内 {@code BuiltInComponents.CAP_TASKS} 同值。 */
    private static final String CAP_TASKS = "tasks";

    @Override
    public Set<String> requires() {
        return Set.of(CAP_TASKS);
    }

    @Override
    public Set<String> provides() {
        return Set.of(CAP_NEXUS);
    }

    @Override
    public void onStart(final CoordinatorContext ctx) {
        // Mili start - fix: 使用 Nexus 专用调度器，不再与公共 hub 共享单线程
        this.computeScheduler = new HubTaskScheduler("Mili-NexusCompute");
        this.manager.start(this.computeScheduler);
        ctx.provide(CAP_NEXUS, this.manager);
        if (this.manager.isEnabled()) {
            LOGGER.info("[Nexus] coordinator component ready");
        } else {
            LOGGER.info("[Nexus] coordinator component installed but disabled by config");
        }
    }

    @Override
    public void onStop(final CoordinatorContext ctx) {
        try {
            this.manager.shutdown();
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus] shutdown failed: {}", t.toString());
        }
        // Mili start - fix: 停掉 Nexus 专用调度器，避免计算/看门狗残留线程
        if (this.computeScheduler != null) {
            this.computeScheduler.close();
            this.computeScheduler = null;
        }
        // Mili end
    }

    @Override
    public String healthDetail() {
        return this.manager.isEnabled()
                ? "running, " + this.manager.diagnostics()
                : "disabled/stopped";
    }

    public NexusManager manager() {
        return this.manager;
    }
}
