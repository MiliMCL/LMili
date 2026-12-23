package net.minecraft.world.level;

import com.google.common.collect.Lists;
import java.util.List;
import net.minecraft.core.BlockPos;

public class PotentialCalculator {
    private final List<PotentialCalculator.PointCharge> charges = Lists.newArrayList();

    // Mili start - fix: spawnPotential is shared by all parallel spawn workers
    // (SpawnState.copyForWorker). addCharge (write) and getPotentialEnergyChange
    // (read) must be mutually exclusive or readers can observe the backing
    // ArrayList mid-resize / mid-add (CME, torn reads, missed charges).
    // Reads take a snapshot copy under the lock (a single arraycopy) and run
    // the O(n) sqrt loop outside it, so workers still compute in parallel and
    // writers only ever wait for the copy, never for a full energy sum.
    public synchronized void addCharge(final BlockPos pos, final double charge) {
        if (charge != 0.0) {
            // immutable(): callers may pass a MutableBlockPos they keep reusing.
            this.charges.add(new PotentialCalculator.PointCharge(pos.immutable(), charge));
        }
    }

    // Mili perf(P0-3): merge worker-local charges (partition order preserved).
    // Called on the tick thread after the createState latch join; the nested
    // lock on `other` only guards against a stray concurrent writer, merges
    // never run concurrently with each other so lock ordering cannot deadlock.
    public synchronized void mergeFrom(final PotentialCalculator other) {
        synchronized (other) {
            this.charges.addAll(other.charges);
        }
    }

    // Mili fix: remove one previously added charge. Used to roll back a spawn
    // whose CreatureSpawnEvent was cancelled when the queued entity addition
    // was applied on the tick thread. No-op if no matching charge exists
    // (e.g. charge was 0 and never stored, or rollback called twice).
    public synchronized void removeCharge(final BlockPos pos, final double charge) {
        if (charge == 0.0) {
            return;
        }
        for (int i = this.charges.size() - 1; i >= 0; i--) {
            final PotentialCalculator.PointCharge point = this.charges.get(i);
            if (point.charge == charge && point.pos.equals(pos)) {
                this.charges.remove(i);
                return;
            }
        }
    }

    public double getPotentialEnergyChange(final BlockPos pos, final double charge) {
        if (charge == 0.0) {
            return 0.0;
        }

        final PotentialCalculator.PointCharge[] snapshot;
        synchronized (this) {
            snapshot = this.charges.toArray(new PotentialCalculator.PointCharge[this.charges.size()]);
        }

        double potentialChange = 0.0;

        for (PotentialCalculator.PointCharge point : snapshot) {
            potentialChange += point.getPotentialChange(pos);
        }

        return potentialChange * charge;
    }
    // Mili end

    private static class PointCharge {
        private final BlockPos pos;
        private final double charge;

        public PointCharge(final BlockPos pos, final double charge) {
            this.pos = pos;
            this.charge = charge;
        }

        public double getPotentialChange(final BlockPos pos) {
            double distSqr = this.pos.distSqr(pos);
            return distSqr == 0.0 ? Double.POSITIVE_INFINITY : this.charge / Math.sqrt(distSqr);
        }
    }
}
