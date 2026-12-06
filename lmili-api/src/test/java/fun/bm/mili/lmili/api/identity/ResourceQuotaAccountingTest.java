package fun.bm.mili.lmili.api.identity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ResourceQuota} 原子预留 / 失败回滚回归测试。
 *
 * <p>守护 S-06 / S-07：准入与占额必须原子；提交同步失败后必须回滚计数，
 * 且回滚不得破坏 §7.1 会计不变量。</p>
 */
class ResourceQuotaAccountingTest {

    private static final PluginId OWNER = PluginId.parse("xucy.quota");

    @Test
    void tryReserveEnforcesLimitsAtomically() {
        final ResourceQuota quota = ResourceQuota.strict(OWNER); // running+queued<=1, queued<=1
        assertTrue(quota.tryReserve(1, 1), "首个预留应成功");
        assertFalse(quota.tryReserve(1, 1), "达到并发上限后应拒绝");
        assertEquals(1L, quota.tasksSubmitted());
        assertEquals(1L, quota.tasksQueued());
        assertTrue(quota.verifyAccounting(), "预留后会计不变量必须成立");
    }

    @Test
    void rollbackSubmissionRestoresCounters() {
        final ResourceQuota quota = ResourceQuota.unlimited(OWNER);
        assertTrue(quota.tryReserve(ResourceQuota.UNLIMITED, ResourceQuota.UNLIMITED));
        assertEquals(1L, quota.tasksSubmitted());
        quota.rollbackSubmission();
        assertEquals(0L, quota.tasksSubmitted(), "回滚后 submitted 必须归零");
        assertEquals(0L, quota.tasksQueued(), "回滚后 queued 必须归零");
        assertTrue(quota.verifyAccounting(), "回滚后会计不变量必须成立");
    }

    @Test
    void cancelledTaskStillCountsAsSubmittedButLeavesQueue() {
        final ResourceQuota quota = ResourceQuota.unlimited(OWNER);
        quota.onTaskSubmit();
        quota.onTaskCancelled();
        assertEquals(1L, quota.tasksSubmitted());
        assertEquals(0L, quota.tasksQueued());
        assertEquals(1L, quota.tasksCancelled());
        assertTrue(quota.verifyAccounting(), "取消路径会计不变量必须成立");
    }
}
