package fun.bm.mili.lmili.api.impl;

import io.papermc.paper.threadedregions.TickRegions;
import fun.bm.mili.lmili.api.ThreadedRegion;
import fun.bm.mili.lmili.api.ThreadedRegionizer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class ThreadedRegionizerImpl implements ThreadedRegionizer {
    private final ServerLevel internal;

    public ThreadedRegionizerImpl(ServerLevel internal) {
        this.internal = internal;
    }

    @Override
    public Collection<ThreadedRegion> getAllRegions() {
        final List<ThreadedRegion> ret = new ArrayList<>();

        this.internal.regioniser.computeForAllRegions(region -> {
            // Mili - 26.3：threadedRegionAPI 字段已不存在，直接包装上游 region
            ret.add(new ThreadedRegionImpl(region));
        });

        return ret;
    }

    @Override
    public ThreadedRegion getAtSynchronized(int chunkX, int chunkZ) {
        final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> got = this.internal.regioniser.getRegionAtSynchronised(chunkX, chunkZ);

        if (got == null) {
            return null;
        }

        // Mili - 26.3：threadedRegionAPI 字段已不存在，直接包装上游 region
        return new ThreadedRegionImpl(got);
    }

    @Override
    public ThreadedRegion getAtUnSynchronized(int chunkX, int chunkZ) {
        final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> got = this.internal.regioniser.getRegionAtUnsynchronised(chunkX, chunkZ);

        if (got == null) {
            return null;
        }

        // Mili - 26.3：threadedRegionAPI 字段已不存在，直接包装上游 region
        return new ThreadedRegionImpl(got);
    }
}