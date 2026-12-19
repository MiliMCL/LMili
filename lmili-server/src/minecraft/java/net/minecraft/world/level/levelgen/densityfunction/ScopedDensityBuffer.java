package net.minecraft.world.level.levelgen.densityfunction;

public class ScopedDensityBuffer extends DensityBuffer implements AutoCloseable {
    private final DensityBufferArena arena;
    private int age;
    private boolean closed;

    public ScopedDensityBuffer(final DensityBufferArena arena, final int capacity, final int size) { // Paper - optimise chunk generation - public
        super(capacity);
        this.size = size;
        this.arena = arena;
    }

    public void restore(final int size) { // Paper - optimise chunk generation - public
        if (size > this.values.length) {
            throw new IllegalArgumentException("Cannot set size larger than buffer capacity");
        }

        if (!this.closed) {
            throw new IllegalArgumentException("Buffer is already in use");
        }

        this.age = 0;
        this.closed = false;
        this.size = size;
    }

    public int incrementAge() { // Paper - optimise chunk generation - public
        return ++this.age;
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            this.arena.release(this);
        }
    }
}
