package fun.bm.mili.lmili.thread.regiontick;

/**
 * Random-tick section index source (12-bit uniform indices).
 *
 * <p>Spark (50/100 bots, 2026-12-29): {@code SimpleThreadLocalRandomSource
 * .nextInt()} from {@code ServerLevel.optimiseRandomTick} cost ~54s self
 * in {@code ThreadLocalRandom.current()} over a ~320s window across
 * tick+slice workers, even with the previous 12-bit reservoir slicing
 * (one call per ~2.7 indices). At 22k ticking chunks x ~24 sections x
 * tickSpeed 3 that is still ~600k nextInt calls per tick.
 *
 * <p>This replaces it with a per-thread xorshift64* generator plus the
 * same bit reservoir, persistent across chunks on the thread. Index
 * selection for random ticking needs uniformity, not cryptographic or
 * seed-reproducible randomness (vanilla/Folia already use a thread-local
 * source whose sequence is not reproducible), so semantics are
 * unchanged: disjoint 12-bit fields of a uniform 64-bit output are
 * uniform over [0, 4096).
 *
 * <p>No threads are created; state is ThreadLocal on the existing
 * tick/slice workers.
 */
public final class RandomTickIndexSource {

    /**
     * Per-thread generator state, also used as a cursor handle:
     * callers that draw many indices in a loop (optimiseRandomTick,
     * one call per section per tickSpeed) fetch the cursor once and
     * draw from it directly. Spark 2026-12-29: ThreadLocal.get under
     * nextIndex() alone was 33.3s inclusive across tick+slice in the
     * 100-bot window -- the per-index ThreadLocal lookup cost more
     * than the xorshift it guarded.
     */
    public static final class State {
        long rng;
        long bits;
        int bitsLeft;

        State() {
            // Seed from nanoTime + thread id; xorshift must not be zero.
            long seed = System.nanoTime() ^ (Thread.currentThread().getId() * 0x9E3779B97F4A7C15L);
            this.rng = seed == 0L ? 0x2545F4914F6CDD1DL : seed;
            // Warm up so early outputs are decorrelated between threads
            // started in the same nanosecond window.
            for (int i = 0; i < 8; i++) {
                next64();
            }
        }

        long next64() {
            long x = this.rng;
            x ^= x >>> 12;
            x ^= x << 25;
            x ^= x >>> 27;
            this.rng = x;
            return x * 0x2545F4914F6CDD1DL;
        }

        /** Next uniform index in [0, 4096) for a 16x16x16 section. */
        public int nextIndex() {
            if (this.bitsLeft < 12) {
                // Refill the reservoir to a full 64 usable bits; the
                // top bitsLeft bits of the new word fall off the end
                // and are simply not counted.
                this.bits |= this.next64() << this.bitsLeft;
                this.bitsLeft = 64;
            }
            final int index = (int) (this.bits & ((16 * 16 * 16) - 1));
            this.bits >>>= 12;
            this.bitsLeft -= 12;
            return index;
        }
    }

    private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);

    // Thread-slot fast path (spark 2026-12-29: cursor() ThreadLocal.get
    // 38s inclusive at 50 bots -- one fetch per chunk, 22k chunks/tick,
    // and the tick/slice threads carry many ThreadLocal entries so the
    // map probe is not cheap). Slots are claimed by identity and never
    // stolen: a colliding thread falls back to the ThreadLocal, so a
    // State is only ever touched by its owning thread. Bounded: 256
    // slots, dead-thread slots simply stay claimed.
    private static final int SLOT_COUNT = 256;
    private static final Thread[] SLOT_OWNERS = new Thread[SLOT_COUNT];
    private static final State[] SLOT_STATES = new State[SLOT_COUNT];

    private RandomTickIndexSource() {
    }

    /** This thread's cursor; fetch once per chunk/loop, not per index. */
    public static State cursor() {
        final Thread current = Thread.currentThread();
        final int slot = (int) (current.getId() & (SLOT_COUNT - 1));
        if (SLOT_OWNERS[slot] == current) {
            return SLOT_STATES[slot];
        }
        synchronized (SLOT_OWNERS) {
            if (SLOT_OWNERS[slot] == null) {
                final State state = new State();
                SLOT_STATES[slot] = state;
                // Owner published last; readers that see the owner
                // must see the state (monitor exit/entry orders it,
                // and the unsynchronized fast path only matches its
                // own thread, which installed it under the monitor).
                SLOT_OWNERS[slot] = current;
                return state;
            }
            if (SLOT_OWNERS[slot] == current) {
                return SLOT_STATES[slot];
            }
        }
        return STATE.get();
    }
}
