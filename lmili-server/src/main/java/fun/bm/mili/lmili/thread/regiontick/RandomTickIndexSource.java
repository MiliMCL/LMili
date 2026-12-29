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

    private static final class State {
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
    }

    private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);

    private RandomTickIndexSource() {
    }

    /** Next uniform index in [0, 4096) for a 16x16x16 section. */
    public static int nextIndex() {
        final State state = STATE.get();
        if (state.bitsLeft < 12) {
            // Refill the reservoir to a full 64 usable bits; the top
            // bitsLeft bits of the new word fall off the end and are
            // simply not counted.
            state.bits |= state.next64() << state.bitsLeft;
            state.bitsLeft = 64;
        }
        final int index = (int) (state.bits & ((16 * 16 * 16) - 1));
        state.bits >>>= 12;
        state.bitsLeft -= 12;
        return index;
    }
}
