package fun.bm.mili.lmili.api.impl;

import io.papermc.paper.threadedregions.TickRegions;
import fun.bm.mili.lmili.api.RegionStats;
import fun.bm.mili.lmili.api.TickRegionData;
import org.bukkit.World;

public class TickRegionDataImpl implements TickRegionData {
    private final TickRegions.TickRegionData internal;

    public TickRegionDataImpl(TickRegions.TickRegionData internal) {
        this.internal = internal;
    }

    @Override
    public World getWorld() {
        return this.internal.world.getWorld();
    }

    @Override
    public long getCurrentTickCount() {
        return this.internal.getCurrentTick();
    }

    @Override
    public RegionStats getRegionStats() {
        // Mili - 26.3：regionStatsAPI 字段已不存在，直接包装上游 RegionStats
        return new RegionStatsImpl(this.internal.getRegionStats());
    }

}