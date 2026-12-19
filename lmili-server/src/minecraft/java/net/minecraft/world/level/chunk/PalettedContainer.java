package net.minecraft.world.level.chunk;

import com.google.common.annotations.VisibleForTesting;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.LongStream;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.util.ExtraCodecs;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ThreadingDetector;
import net.minecraft.util.ZeroBitStorage;
import org.jspecify.annotations.Nullable;

public class PalettedContainer<T> implements PaletteResize<T>, PalettedContainerRO<T> {
    private static final int MIN_PALETTE_BITS = 0;
    public volatile PalettedContainer.Data<T> data; // Paper - optimise collisions - public
    public final Strategy<T> strategy; // Paper - optimise chunk generation - public
    private final T @Nullable [] presetValues; // Paper - Anti-Xray - Add preset values
    //private final ThreadingDetector threadingDetector = new ThreadingDetector("PalettedContainer"); // Paper - unused

    public void acquire() {
        // this.threadingDetector.checkAndLock(); // Paper - disable this - use proper synchronization
    }

    public void release() {
        // this.threadingDetector.checkAndUnlock(); // Paper - disable this - use proper synchronization
    }

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray
    public static <T> Codec<PalettedContainer<T>> codecRW(final Codec<T> elementCodec, final Strategy<T> strategy, final T defaultValue) {
        // Paper start - Anti-Xray - Add preset values
        return codecRW(elementCodec, strategy, defaultValue, null);
    }
    public static <T> Codec<PalettedContainer<T>> codecRW(final Codec<T> elementCodec, final Strategy<T> strategy, final T defaultValue,
                                                          final T @Nullable [] presetValues) {
        // Paper end - Anti-Xray - Add preset values
        PalettedContainerRO.Unpacker<T, PalettedContainer<T>> unpacker = (strategy1, packedData) -> unpack(strategy1, packedData, defaultValue, presetValues); // Paper - Anti-Xray
        return codec(elementCodec, strategy, defaultValue, unpacker);
    }

    public static <T> Codec<PalettedContainerRO<T>> codecRO(final Codec<T> elementCodec, final Strategy<T> strategy, final T defaultValue) {
        PalettedContainerRO.Unpacker<T, PalettedContainerRO<T>> unpacker = (s, data) -> unpack(s, data, defaultValue, null).map(e -> (PalettedContainerRO<T>)e); // Paper - Anti-Xray - Add preset values
        return codec(elementCodec, strategy, defaultValue, unpacker);
    }

    private static <T, C extends PalettedContainerRO<T>> Codec<C> codec(
        final Codec<T> elementCodec, final Strategy<T> strategy, final T defaultValue, final PalettedContainerRO.Unpacker<T, C> unpacker
    ) {
        return RecordCodecBuilder.<PalettedContainerRO.PackedData>create(
                i -> i.group(
                        elementCodec.mapResult(ExtraCodecs.orElsePartial(defaultValue))
                            .listOf()
                            .fieldOf("palette")
                            .forGetter(PalettedContainerRO.PackedData::paletteEntries),
                        Codec.LONG_STREAM.lenientOptionalFieldOf("data").forGetter(PalettedContainerRO.PackedData::storage)
                    )
                    .apply(i, PalettedContainerRO.PackedData::new)
            )
            .comapFlatMap(
                discData -> unpacker.read(strategy, (PalettedContainerRO.PackedData<T>)discData), palettedContainer -> palettedContainer.pack(strategy)
            );
    }

    // Paper start - optimise palette reads
    private static <T> T readPalette(final PalettedContainer.Data<T> data, final int paletteIdx) {
        final Palette<T> palette = data.palette;
        if (palette instanceof ca.spottedleaf.moonrise.patches.fast_palette.FastHashMapPalette<T> hashMapPalette) {
            return hashMapPalette.valueFor(paletteIdx);
        }
        return palette.valueFor(paletteIdx);
    }
    // Paper end - optimise palette reads

    // Paper start - Anti-Xray - Add preset values
    private PalettedContainer(final Strategy<T> strategy, final Configuration dataConfiguration, final BitStorage storage, final Palette<T> palette,
                              final List<T> values, final T defaultValue, final T @Nullable [] presetValues) {
        this.presetValues = presetValues;
        // Paper end - Anti-Xray - Add preset values
        this.strategy = strategy;
        this.data = new PalettedContainer.Data<>(dataConfiguration, storage, palette);
        // Paper start - Anti-Xray
        if (presetValues != null
            && (dataConfiguration instanceof Configuration.Simple simpleFactory && simpleFactory.factory() == Strategy.SINGLE_VALUE_PALETTE_FACTORY
            ? this.data.palette.valueFor(0) != defaultValue
            : !(dataConfiguration instanceof Configuration.Global))) {
            // In 1.18 Mojang unfortunately removed code that already handled possible resize operations on read from disk for us
            // We readd this here but in a smarter way than it was before
            int maxSize = 1 << dataConfiguration.bitsInMemory();

            for (int i = 0; i < presetValues.length; i++) {
                if (this.data.palette.getSize() >= maxSize) {
                    java.util.Set<T> allValues = new java.util.HashSet<>(values);
                    int duplicates = values.size() - allValues.size();
                    allValues.addAll(Arrays.asList(presetValues));
                    int newBits = net.minecraft.util.Mth.ceillog2(allValues.size() + duplicates);

                    if (newBits > dataConfiguration.bitsInMemory()) {
                        this.onResize(newBits, null);
                    } else {
                        for (int j = i; j < presetValues.length; j++) {
                            this.data.palette.idFor(presetValues[j], this);
                        }
                    }

                    break;
                }

                this.data.palette.idFor(presetValues[i], this);
            }
        }
        // Paper end - Anti-Xray
    }

    private PalettedContainer(final PalettedContainer<T> source, final T @Nullable [] presetValues) { // Paper - Anti-Xray - Add preset values
        this.presetValues = presetValues; // Paper - Anti-Xray - Add preset values
        this.strategy = source.strategy;
        this.data = source.data.copy();
    }

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray
    public PalettedContainer(final T initialValue, final Strategy<T> strategy) {
        // Paper start - Anti-Xray - Add preset values
        this(initialValue, strategy, null);
    }
    public PalettedContainer(final T initialValue, final Strategy<T> strategy, final T @Nullable [] presetValues) {
        this.presetValues = presetValues;
        // Paper end - Anti-Xray
        this.strategy = strategy;
        this.data = this.createOrReuseData(null, 0);
        this.data.palette.idFor(initialValue, this);
    }

    private PalettedContainer.Data<T> createOrReuseData(final PalettedContainer.@Nullable Data<T> oldData, final int targetBits) {
        Configuration dataConfiguration = this.strategy.getConfigurationForBitCount(targetBits);
        if (oldData != null && dataConfiguration.equals(oldData.configuration())) {
            return oldData;
        }

        BitStorage storage = dataConfiguration.bitsInMemory() == 0
            ? new ZeroBitStorage(this.strategy.entryCount())
            : new SimpleBitStorage(dataConfiguration.bitsInMemory(), this.strategy.entryCount());
        Palette<T> palette = dataConfiguration.createPalette(this.strategy, List.of());
        return new PalettedContainer.Data<>(dataConfiguration, storage, palette);
    }

    // Paper start - Anti-Xray
    private void addPresetValues() {
        if (this.presetValues != null && !(this.data.configuration() instanceof Configuration.Global)) {
            for (T presetValue : this.presetValues) {
                this.data.palette.idFor(presetValue, this);
            }
        }
    }
    // Paper end - Anti-Xray

    @Override
    public synchronized int onResize(int bits, final T lastAddedValue) { // Paper - synchronize // Paper start - Anti-Xray - remove final
        PalettedContainer.Data<T> oldData = this.data;
        // Paper start - Anti-Xray - Add preset values
        if (this.presetValues != null && lastAddedValue != null && oldData.configuration() instanceof Configuration.Simple simpleFactory && simpleFactory.factory() == Strategy.SINGLE_VALUE_PALETTE_FACTORY) {
            int duplicates = 0;
            List<T> presetValues = Arrays.asList(this.presetValues);
            duplicates += presetValues.contains(lastAddedValue) ? 1 : 0;
            duplicates += presetValues.contains(oldData.palette.valueFor(0)) ? 1 : 0;
            final int size = 1 << this.strategy.getConfigurationForBitCount(bits).bitsInMemory();
            bits = net.minecraft.util.Mth.ceillog2(size + presetValues.size() - duplicates);
        }
        // Paper end - Anti-Xray
        PalettedContainer.Data<T> newData = this.createOrReuseData(oldData, bits);
        newData.copyFrom(oldData.palette, oldData.storage);
        this.data = newData;
        // Paper start - Anti-Xray
        this.addPresetValues();
        return lastAddedValue == null ? -1 : newData.palette.idFor(lastAddedValue, PaletteResize.noResizeExpected());
        // Paper end - Anti-Xray
    }
    // Paper end - Anti-Xray

    public synchronized T getAndSet(final int x, final int y, final int z, final T value) { // Paper - synchronize
        this.acquire();

        try {
            return this.getAndSet(this.strategy.getIndex(x, y, z), value);
        } finally {
            this.release();
        }
    }

    public T getAndSetUnchecked(final int x, final int y, final int z, final T value) {
        return this.getAndSet(this.strategy.getIndex(x, y, z), value);
    }

    private T getAndSet(final int index, final T value) {
        // Paper start - optimise palette reads
        final int paletteIdx = this.data.palette.idFor(value, this);
        final PalettedContainer.Data<T> data = this.data;
        final int prev = data.storage.getAndSet(index, paletteIdx);
        return readPalette(data, prev);
        // Paper end - optimise palette reads
    }

    public synchronized void set(final int x, final int y, final int z, final T value) { // Paper - synchronize
        this.acquire();

        try {
            this.set(this.strategy.getIndex(x, y, z), value);
        } finally {
            this.release();
        }
    }

    public void set(final int index, final T value) { // Paper - optimise chunk generation - public
        int id = this.data.palette.idFor(value, this);
        this.data.storage.set(index, id);
    }

    @Override
    public T get(final int x, final int y, final int z) {
        return this.get(this.strategy.getIndex(x, y, z));
    }

    public T get(final int index) { // Paper - public
        // Paper start - optimise palette reads
        final PalettedContainer.Data<T> data = this.data;
        return readPalette(data, data.storage.get(index));
        // Paper end - optimise palette reads
    }

    @Override
    public void getAll(final Consumer<T> consumer) {
        Palette<T> palette = this.data.palette();
        IntSet allExistingEntries = new IntArraySet();
        this.data.storage.getAll(allExistingEntries::add);
        allExistingEntries.forEach(state -> consumer.accept(palette.valueFor(state)));
    }

    public synchronized void read(final FriendlyByteBuf buffer) { // Paper - synchronize
        this.acquire();

        try {
            int newBits = buffer.readByte();
            PalettedContainer.Data<T> newData = this.createOrReuseData(this.data, newBits);
            newData.palette.read(buffer, this.strategy.globalMap());
            buffer.readFixedSizeLongArray(newData.storage.getRaw());
            this.data = newData;
            this.addPresetValues(); // Paper - Anti-Xray - Add preset values (inefficient, but this isn't used by the server)
        } finally {
            this.release();
        }
    }

    @Override
    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray
    public synchronized void write(final FriendlyByteBuf buffer) { // Paper - synchronize
        // Paper start - Anti-Xray - add parameters
        this.write(buffer, null, 0);
    }
    @Override
    public synchronized void write(final FriendlyByteBuf buffer, final io.papermc.paper.antixray.@Nullable ChunkPacketInfo<T> chunkPacketInfo,
                                   final int chunkSectionIndex) { // Paper - synchronize
        // Paper end - Anti-Xray - add parameters
        this.acquire();

        try {
            // Paper start - Anti-Xray
            this.data.write(buffer, this.strategy.globalMap(), chunkPacketInfo, chunkSectionIndex);
            if (chunkPacketInfo != null) {
                chunkPacketInfo.setPresetValues(chunkSectionIndex, this.presetValues);
            }
            // Paper end - Anti-Xray
        } finally {
            this.release();
        }
    }

    @VisibleForTesting
    public static <T> DataResult<PalettedContainer<T>> unpack(final Strategy<T> strategy, final PalettedContainerRO.PackedData<T> discData, final T defaultValue, final T @Nullable [] presetValues) { // Paper - Anti-Xray
        List<T> paletteEntries = discData.paletteEntries();
        int entryCount = strategy.entryCount();
        Configuration storedConfiguration = strategy.getConfigurationForPaletteSize(paletteEntries.size());
        int bitsOnDisc = storedConfiguration.bitsInStorage();
        if (discData.bitsPerEntry() != -1 && bitsOnDisc != discData.bitsPerEntry()) {
            return DataResult.error(() -> "Invalid bit count, calculated " + bitsOnDisc + ", but container declared " + discData.bitsPerEntry());
        }

        BitStorage storage;
        Palette<T> palette;
        if (storedConfiguration.bitsInMemory() == 0) {
            palette = storedConfiguration.createPalette(strategy, paletteEntries);
            storage = new ZeroBitStorage(entryCount);
        } else {
            Optional<LongStream> dataOpt = discData.storage();
            if (dataOpt.isEmpty()) {
                return DataResult.error(() -> "Missing values for non-zero storage");
            }

            long[] data = dataOpt.get().toArray();

            try {
                if (!storedConfiguration.alwaysRepack() && storedConfiguration.bitsInMemory() == bitsOnDisc) {
                    palette = storedConfiguration.createPalette(strategy, paletteEntries);
                    storage = new SimpleBitStorage(storedConfiguration.bitsInMemory(), entryCount, data);
                } else {
                    Palette<T> oldPalette = new HashMapPalette<>(bitsOnDisc, paletteEntries);
                    SimpleBitStorage oldStorage = new SimpleBitStorage(bitsOnDisc, entryCount, data);
                    Palette<T> newPalette = storedConfiguration.createPalette(strategy, paletteEntries);
                    int[] newContents = reencodeContents(oldStorage, oldPalette, newPalette);
                    palette = newPalette;
                    storage = new SimpleBitStorage(storedConfiguration.bitsInMemory(), entryCount, newContents);
                }
            } catch (SimpleBitStorage.InitializationException exception) {
                return DataResult.error(() -> "Failed to read PalettedContainer: " + exception.getMessage());
            }
        }

        return DataResult.success(new PalettedContainer<>(strategy, storedConfiguration, storage, palette, paletteEntries, defaultValue, presetValues)); // Paper - Anti-Xray - Add preset values
    }

    // Paper start - optimise PalettedContainer packing
    private static final ThreadLocal<ca.spottedleaf.moonrise.patches.bitstorage.PaletteReadoutCache> READOUT_CACHE = ThreadLocal.withInitial(() -> {
        return new ca.spottedleaf.moonrise.patches.bitstorage.PaletteReadoutCache();
    });
    private static final boolean DEBUG_PACKING = false;
    private static <T> void validate(List<T> palette, long[] data, int bits,
                                     BitStorage againstStorage, Palette<T> againstPalette) {
        BitStorage storage = data == null ? new ZeroBitStorage(againstStorage.getSize()) :
            new SimpleBitStorage(bits, againstStorage.getSize(), data);

        for (int i = 0; i < storage.getSize(); ++i) {
            T expect = againstPalette.valueFor(againstStorage.get(i));
            T got = palette.get(storage.get(i));

            if (expect != got) {
                throw new IllegalStateException();
            }
        }
    }
    // Paper end - optimise PalettedContainer packing

    @Override
    public synchronized PalettedContainerRO.PackedData<T> pack(final Strategy<T> strategy) { // Paper - synchronize
        // Paper start - optimise PalettedContainer packing
        this.acquire();

        try {
            final PalettedContainer.Data<T> data = this.data;

            final BitStorage storage = data.storage();
            final Palette<T> palette = data.palette();

            final ca.spottedleaf.moonrise.patches.bitstorage.PaletteReadoutCache readoutCache = READOUT_CACHE.get();

            final boolean zero = !readoutCache.readout(storage, palette);

            final int newPaletteSize = zero ? 1 : readoutCache.newPaletteCount;
            final List<T> newPalette = new java.util.ArrayList<>(newPaletteSize);
            final long[] dataArray;
            final Configuration configuration = strategy.getConfigurationForPaletteSize(newPaletteSize);
            final int bitsToUse = configuration.bitsInStorage();
            if (zero) {
                newPalette.add(palette.valueFor(0));
                if (bitsToUse == 0) {
                    dataArray = null;
                } else {
                    dataArray = new SimpleBitStorage(bitsToUse, storage.getSize()).getRaw();
                }
            } else {
                if (bitsToUse != 0 && newPaletteSize == palette.getSize() && bitsToUse == storage.getBits()) {
                    // palette and bits are identical, so we can just use the old data

                    final List<T> oldPalette = new java.util.ArrayList<>(newPaletteSize);
                    for (int i = 0; i < newPaletteSize; ++i) {
                        oldPalette.add(palette.valueFor(i));
                    }

                    // avoid holding references to palette entries
                    Arrays.fill(readoutCache.newPalette, 0, newPaletteSize, null);

                    // we need to use the copy cache here, as some bad mods may write to the container off-thread which
                    // may leave the palette desynced

                    final long[] cpy = Arrays.copyOf(readoutCache.copyCache, storage.getRaw().length);

                    if (DEBUG_PACKING) {
                        validate(oldPalette, cpy, bitsToUse, storage, palette);
                    }

                    return new PalettedContainerRO.PackedData<>(oldPalette, Optional.of(Arrays.stream(cpy)), bitsToUse);
                } else {
                    final Object[] newPaletteRaw = readoutCache.newPalette;
                    java.util.Objects.checkFromToIndex(0, readoutCache.newPaletteCount, newPaletteRaw.length);
                    for (int i = 0, len = readoutCache.newPaletteCount; i < len; ++i) {
                        final T entry = (T)newPaletteRaw[i];
                        // avoid holding references to palette entries
                        newPaletteRaw[i] = null;
                        newPalette.add(entry);
                    }

                    if (bitsToUse == 0) {
                        dataArray = null;
                    } else {
                        dataArray = readoutCache.repack(bitsToUse, storage.getSize()).getRaw();
                    }
                }
            }

            if (DEBUG_PACKING) {
                validate(newPalette, dataArray, bitsToUse, storage, palette);
            }

            // why does this trash use streams...?
            return new PalettedContainerRO.PackedData<>(newPalette, dataArray == null ? Optional.empty() : Optional.of(Arrays.stream(dataArray)), bitsToUse);
        } finally {
            this.release();
        }
        // Paper end - optimise PalettedContainer packing
    }

    private static <T> int[] reencodeContents(final BitStorage storage, final Palette<T> oldPalette, final Palette<T> newPalette) {
        int[] buffer = new int[storage.getSize()];
        storage.unpack(buffer);
        PaletteResize<T> dummyResizer = PaletteResize.noResizeExpected();
        int lastReadId = -1;
        int lastWrittenId = -1;

        for (int index = 0; index < buffer.length; index++) {
            int id = buffer[index];
            if (id != lastReadId) {
                lastReadId = id;
                lastWrittenId = newPalette.idFor(oldPalette.valueFor(id), dummyResizer);
            }

            buffer[index] = lastWrittenId;
        }

        return buffer;
    }

    @Override
    public int getSerializedSize() {
        return this.data.getSerializedSize(this.strategy.globalMap());
    }

    @Override
    public int bitsPerEntry() {
        return this.data.storage().getBits();
    }

    @Override
    public boolean maybeHas(final Predicate<T> predicate) {
        return this.data.palette.maybeHas(predicate);
    }

    @Override
    public void forEachInPalette(final Consumer<T> consumer) {
        for (int i = 0; i < this.data.palette.getSize(); i++) {
            consumer.accept(this.data.palette.valueFor(i));
        }
    }

    @Override
    public PalettedContainer<T> copy() {
        return new PalettedContainer<>(this, this.presetValues); // Paper - Anti-Xray - Add preset values
    }

    @Override
    public PalettedContainer<T> recreate() {
        return new PalettedContainer<>(this.data.palette.valueFor(0), this.strategy, this.presetValues); // Paper - Anti-Xray - Add preset values
    }

    @Override
    public void count(final PalettedContainer.CountConsumer<T> output) {
        if (this.data.palette.getSize() == 1) {
            output.accept(this.data.palette.valueFor(0), this.data.storage.getSize());
        } else {
            Int2IntOpenHashMap counts = new Int2IntOpenHashMap();
            this.data.storage.getAll(state -> counts.addTo(state, 1));
            counts.int2IntEntrySet().forEach(entry -> output.accept(this.data.palette.valueFor(entry.getIntKey()), entry.getIntValue()));
        }
    }

    @FunctionalInterface
    public interface CountConsumer<T> {
        void accept(final T entry, final int count);
    }

    public record Data<T>(Configuration configuration, BitStorage storage, Palette<T> palette) { // Paper - public
        public void copyFrom(final Palette<T> oldPalette, final BitStorage oldStorage) {
            PaletteResize<T> dummyResizer = PaletteResize.noResizeExpected();
            if (oldPalette.getSize() == 1) {
                T value = oldPalette.valueFor(0);
                this.storage.fill(this.palette.idFor(value, dummyResizer));
            } else {
                int lastOldId = -1;
                int newId = -1;

                for (int i = 0; i < oldStorage.getSize(); i++) {
                    int oldId = oldStorage.get(i);
                    if (oldId != lastOldId) {
                        T value = oldPalette.valueFor(oldId);
                        newId = this.palette.idFor(value, dummyResizer);
                        lastOldId = oldId;
                    }

                    this.storage.set(i, newId);
                }
            }
        }

        public int getSerializedSize(final IdMap<T> globalMap) {
            return 1 + this.palette.getSerializedSize(globalMap) + this.storage.getRaw().length * 8;
        }

        public void write(final FriendlyByteBuf buffer, final IdMap<T> globalMap, final io.papermc.paper.antixray.@Nullable ChunkPacketInfo<T> chunkPacketInfo, final int chunkSectionIndex) { // Paper - Anti-Xray - Add chunk packet info
            buffer.writeByte(this.storage.getBits());
            this.palette.write(buffer, globalMap);
            // Paper start - Anti-Xray - Add chunk packet info
            if (chunkPacketInfo != null) {
                chunkPacketInfo.setBits(chunkSectionIndex, this.configuration.bitsInMemory());
                chunkPacketInfo.setPalette(chunkSectionIndex, this.palette);
                chunkPacketInfo.setIndex(chunkSectionIndex, buffer.writerIndex());
            }
            // Paper end - Anti-Xray - Add chunk packet info
            buffer.writeFixedSizeLongArray(this.storage.getRaw());
        }

        public PalettedContainer.Data<T> copy() {
            return new PalettedContainer.Data<>(this.configuration, this.storage.copy(), this.palette.copy());
        }
    }
}
