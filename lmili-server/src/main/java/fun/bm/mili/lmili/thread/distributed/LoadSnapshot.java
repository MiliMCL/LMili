package fun.bm.mili.lmili.thread.distributed;

import java.util.List;

/**
 * 负载交换格式 —— 三层分布式协调调度中 A/C 层之间传递的
 * 不可变负载快照（见 DISTRIBUTED-SCHEDULING.md §3）。
 *
 * <p>自治调度器（A 层）周期性发布 {@link SchedulerLoad}，
 * 全局负载协调器（C 层）收集后广播给所有自治调度器
 * （peer view），并据此做 region 分配/再平衡决策。
 * 快照是值对象：发布后不再修改，读取方无需同步；
 * {@code publishedNanos} 用于判定快照新鲜度，过期快照
 * 不参与再平衡决策。</p>
 */
public final class LoadSnapshot {

    private LoadSnapshot() {
    }

    /**
     * 单个 region 的负载：tick 耗时 EMA（纳秒）、邮箱积压、
     * 重试积压、本地/分布式队列中属于该 region 的任务数。
     */
    public record RegionLoad(long regionId,
                             long tickEmaNanos,
                             long lastTickNanos,
                             int mailboxSize,
                             int retrySize,
                             int queuedTasks) {

        /** region 负载分（协调器排序/迁移选择用，单位近似纳秒）。 */
        public double score() {
            return tickEmaNanos
                    + mailboxSize * 1_000.0
                    + retrySize * 1_000.0
                    + queuedTasks * 10_000.0;
        }
    }

    /**
     * 单个自治调度器的负载：所管 region 数、各 region 负载明细、
     * 分布式任务队列中归属本调度器的深度、邮箱总积压。
     */
    public record SchedulerLoad(int schedulerId,
                                int regionCount,
                                long totalTickEmaNanos,
                                int queueDepth,
                                int mailboxBacklog,
                                int retryBacklog,
                                long publishedNanos,
                                List<RegionLoad> regions) {

        public SchedulerLoad {
            regions = regions == null ? List.of() : List.copyOf(regions);
        }

        /**
         * 调度器负载分：tick 耗时为主，队列/邮箱积压折算为
         * 等效纳秒。C 层再平衡与 A 层窃取决策共用同一口径，
         * 避免两层对「谁忙」的判断不一致。
         */
        public double score() {
            return totalTickEmaNanos
                    + queueDepth * 10_000.0
                    + mailboxBacklog * 1_000.0
                    + retryBacklog * 1_000.0;
        }

        /** 快照是否仍新鲜（age 不超过 maxAgeNanos）。 */
        public boolean isFresh(final long nowNanos, final long maxAgeNanos) {
            return nowNanos - publishedNanos <= maxAgeNanos;
        }
    }
}
