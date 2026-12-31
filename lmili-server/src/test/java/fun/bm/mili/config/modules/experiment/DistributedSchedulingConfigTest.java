package fun.bm.mili.config.modules.experiment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 分布式调度模式解析：非法值回退 unified，不静默启用新路径。 */
class DistributedSchedulingConfigTest {

    @Test
    void parseMode() {
        assertEquals(DistributedSchedulingConfig.Mode.HYBRID,
                DistributedSchedulingConfig.parseMode("hybrid"));
        assertEquals(DistributedSchedulingConfig.Mode.HYBRID,
                DistributedSchedulingConfig.parseMode(" Hybrid "));
        assertEquals(DistributedSchedulingConfig.Mode.DISTRIBUTED,
                DistributedSchedulingConfig.parseMode("distributed"));
        assertEquals(DistributedSchedulingConfig.Mode.DISTRIBUTED,
                DistributedSchedulingConfig.parseMode(" Distributed "));
        assertEquals(DistributedSchedulingConfig.Mode.UNIFIED,
                DistributedSchedulingConfig.parseMode("unified"));
        assertEquals(DistributedSchedulingConfig.Mode.UNIFIED,
                DistributedSchedulingConfig.parseMode("distributde"));
        assertEquals(DistributedSchedulingConfig.Mode.UNIFIED,
                DistributedSchedulingConfig.parseMode(null));
        assertEquals(DistributedSchedulingConfig.Mode.UNIFIED,
                DistributedSchedulingConfig.parseMode(""));
    }
}
