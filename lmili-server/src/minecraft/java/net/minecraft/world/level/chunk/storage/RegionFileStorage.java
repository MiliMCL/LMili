package net.minecraft.world.level.chunk.storage;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StreamTagVisitor;
import net.minecraft.util.ExceptionCollector;
import net.minecraft.util.FileUtil;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

public class RegionFileStorage implements AutoCloseable, ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage { // Paper - rewrite chunk system
    private static final org.slf4j.Logger LOGGER = com.mojang.logging.LogUtils.getLogger(); // Paper - rewrite chunk system
    public static final String ANVIL_EXTENSION = ".mca";
    private static final int MAX_CACHE_SIZE = 256;
    private final Long2ObjectLinkedOpenHashMap<abomination.IRegionFile> regionCache = new Long2ObjectLinkedOpenHashMap<>();  // Lmili - Configurable region file format
    private final RegionStorageInfo info;
    private final Path folder;
    private final boolean sync;

    // Paper start - rewrite chunk system
    private static final int REGION_SHIFT = 5;
    private static final int MAX_NON_EXISTING_CACHE = 1024 * 4;
    private final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet nonExistingRegionFiles = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
    private static String getRegionFileName(final int chunkX, final int chunkZ) {
        return "r." + (chunkX >> REGION_SHIFT) + "." + (chunkZ >> REGION_SHIFT) + getExtensionName(); // Lmili - Configurable region file format
    }
    // Lmili start - Configurable region file format
    public static abomination.IRegionFile createNew(RegionStorageInfo info, Path filePath, Path folder, boolean sync) throws IOException{
        final fun.bm.mili.lmili.enums.EnumRegionFormat regionFormat = fun.bm.mili.config.modules.function.RegionFormatConfig.regionFormat;
        final String fullFileName = filePath.getFileName().toString();
        final String[] fullNameSplit = fullFileName.split("\\.");
        final String extensionName = fullNameSplit[fullNameSplit.length - 1];

        if (!regionFormat.getArgument().equalsIgnoreCase(extensionName)) {
            throw new RuntimeException("Invalid region file format: " + extensionName + " expected " + regionFormat.getArgument()); // Mili - setFatalException unavailable; throw instead
        }

        return regionFormat.getCreator().create(new fun.bm.mili.lmili.utils.RegionCreatorInfo(info, filePath, folder, sync));
    }

    public static String getExtensionName() {
        return "." + fun.bm.mili.config.modules.function.RegionFormatConfig.regionFormat.getArgument();
    }

    // Lmili start - bidirectional region file resolution & conversion
    // LINEAR_V2 support has been removed and b_linear has been renamed to o_linear. Existing worlds
    // may contain region files using those old extensions, the vanilla MCA format, or the o_linear
    // format. On access, the missing configured format is produced from whatever exists:
    //   O_LINEAR configured:
    //     1) target o_linear exists
    //     2) legacy b_linear/linear exists -> atomic rename (OptimizedLinearRegionFile migrates the
    //        bucket layout, if any, on load)
    //     3) mca exists -> convert to o_linear via a temp file, atomically publish, back up the mca
    //   MCA configured:
    //     1) target mca exists
    //     2) o_linear / b_linear / linear exists -> convert to mca via a temp file, publish, back up
    private static final String[] LEGACY_REGION_EXTENSIONS = new String[]{".b_linear", ".linear"};
    private static final String[] LINEAR_EXTENSIONS = new String[]{".o_linear", ".b_linear", ".linear"};
    private static final String MCA_BACKUP_SUFFIX = ".bak";

    private Path resolveRegionFileWithLegacyConversion(final int chunkX, final int chunkZ) throws IOException {
        final Path regionPath = this.folder.resolve(getRegionFileName(chunkX, chunkZ));

        if (java.nio.file.Files.exists(regionPath)) {
            return regionPath;
        }

        final int regionX = chunkX >> REGION_SHIFT;
        final int regionZ = chunkZ >> REGION_SHIFT;
        final String baseName = "r." + regionX + "." + regionZ;

        final fun.bm.mili.lmili.enums.EnumRegionFormat configured =
                fun.bm.mili.config.modules.function.RegionFormatConfig.regionFormat;

        if (configured == fun.bm.mili.lmili.enums.EnumRegionFormat.O_LINEAR) {
            // legacy b_linear/linear is the same format under an old extension -> rename, no data rewrite
            for (final String legacyExt : LEGACY_REGION_EXTENSIONS) {
                final Path legacyPath = this.folder.resolve(baseName + legacyExt);
                if (java.nio.file.Files.exists(legacyPath)) {
                    moveReplace(legacyPath, regionPath);
                    return regionPath;
                }
            }

            final Path mcaPath = this.folder.resolve(baseName + ANVIL_EXTENSION);
            if (java.nio.file.Files.exists(mcaPath)) {
                this.convertMcaToOlinear(mcaPath, regionPath, regionX, regionZ);
                return regionPath;
            }
        } else {
            // MCA configured: convert any linear-format region back to the vanilla Anvil format
            for (final String linearExt : LINEAR_EXTENSIONS) {
                final Path linearPath = this.folder.resolve(baseName + linearExt);
                if (java.nio.file.Files.exists(linearPath)) {
                    this.convertLinearToMca(linearPath, regionPath, regionX, regionZ);
                    return regionPath;
                }
            }
        }

        return regionPath;
    }

    private void convertMcaToOlinear(final Path mcaPath, final Path olinearPath,
                                     final int regionX, final int regionZ) throws IOException {
        final String tmpName = olinearPath.getFileName().toString() + ".tmp";
        final Path tmpPath = olinearPath.resolveSibling(tmpName);
        final Path tmpSwapPath = olinearPath.resolveSibling(tmpName + ".swp");

        // Remove stale artifacts from a previously interrupted conversion so OptimizedLinearRegionFile
        // starts clean (its master parser would otherwise try to load the stale master file).
        java.nio.file.Files.deleteIfExists(tmpPath);
        java.nio.file.Files.deleteIfExists(tmpSwapPath);

        final int chunkCount = fun.bm.mili.lmili.data.McaToOlinearConverter.convert(
                mcaPath, tmpPath, this.info, this.folder, regionX, regionZ,
                fun.bm.mili.config.modules.function.RegionFormatConfig.linearCompressionLevel,
                fun.bm.mili.config.modules.function.RegionFormatConfig.olinearFlusher
        );

        // Publish the converted region, then back up the source MCA for reversibility.
        moveReplace(tmpPath, olinearPath);

        final Path backupPath = mcaPath.resolveSibling(mcaPath.getFileName().toString() + MCA_BACKUP_SUFFIX);
        moveReplace(mcaPath, backupPath);

        LOGGER.info("Migrated region {} from MCA to O_LINEAR ({} chunks; original kept at {})",
                olinearPath.getFileName(), chunkCount, backupPath.getFileName());
    }

    private void convertLinearToMca(final Path linearPath, final Path mcaPath,
                                    final int regionX, final int regionZ) throws IOException {
        final String tmpName = mcaPath.getFileName().toString() + ".tmp";
        final Path tmpPath = mcaPath.resolveSibling(tmpName);

        java.nio.file.Files.deleteIfExists(tmpPath);

        final int chunkCount = fun.bm.mili.lmili.data.OlinearToMcaConverter.convert(
                linearPath, tmpPath, this.info, this.folder, regionX, regionZ,
                fun.bm.mili.config.modules.function.RegionFormatConfig.linearCompressionLevel
        );

        moveReplace(tmpPath, mcaPath);

        final Path backupPath = linearPath.resolveSibling(linearPath.getFileName().toString() + MCA_BACKUP_SUFFIX);
        moveReplace(linearPath, backupPath);

        LOGGER.info("Migrated region {} from {} to MCA ({} chunks; original kept at {})",
                mcaPath.getFileName(), linearPath.getFileName(), chunkCount, backupPath.getFileName());
    }

    private static void moveReplace(final Path source, final Path target) throws IOException {
        try {
            java.nio.file.Files.move(source, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (final java.nio.file.AtomicMoveNotSupportedException atomicFailure) {
            java.nio.file.Files.move(source, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
    // Lmili end

    private boolean doesRegionFilePossiblyExist(final long position) {
        synchronized (this.nonExistingRegionFiles) {
            if (this.nonExistingRegionFiles.contains(position)) {
                this.nonExistingRegionFiles.addAndMoveToFirst(position);
                return false;
            }
            return true;
        }
    }

    private void createRegionFile(final long position) {
        synchronized (this.nonExistingRegionFiles) {
            this.nonExistingRegionFiles.remove(position);
        }
    }

    private void markNonExisting(final long position) {
        synchronized (this.nonExistingRegionFiles) {
            if (this.nonExistingRegionFiles.addAndMoveToFirst(position)) {
                while (this.nonExistingRegionFiles.size() >= MAX_NON_EXISTING_CACHE) {
                    this.nonExistingRegionFiles.removeLastLong();
                }
            }
        }
    }

    @Override
    public final boolean moonrise$doesRegionFileNotExistNoIO(final int chunkX, final int chunkZ) {
        return !this.doesRegionFilePossiblyExist(ChunkPos.pack(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
    }

    @Override
    public synchronized final abomination.IRegionFile moonrise$getRegionFileIfLoaded(final int chunkX, final int chunkZ) { // Lmili - Configurable region file format
        return this.regionCache.getAndMoveToFirst(ChunkPos.pack(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
    }

    @Override
    public synchronized final abomination.IRegionFile moonrise$getRegionFileIfExists(final int chunkX, final int chunkZ) throws IOException {  // Lmili - Configurable region file format
        final long key = ChunkPos.pack(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT);

        abomination.IRegionFile ret = this.regionCache.getAndMoveToFirst(key);  // Lmili - Configurable region file format
        if (ret != null) {
            return ret;
        }

        if (!this.doesRegionFilePossiblyExist(key)) {
            return null;
        }

        final int cacheSize = io.papermc.paper.configuration.GlobalConfiguration.get() == null ? 256 : io.papermc.paper.configuration.GlobalConfiguration.get().misc.regionFileCacheSize; // Paper - Sanitise RegionFileCache and make configurable - Config not available during initial FileFixerUpper run

        if (this.regionCache.size() >= cacheSize) {
            this.regionCache.removeLast().close();
        }

        final Path regionPath = this.resolveRegionFileWithLegacyConversion(chunkX, chunkZ);

        if (!java.nio.file.Files.exists(regionPath)) {
            this.markNonExisting(key);
            return null;
        }

        this.createRegionFile(key);

        FileUtil.createDirectoriesSafe(this.folder);

        ret = this.createNew(this.info, regionPath, this.folder, this.sync);  // Lmili - Configurable region file format

        this.regionCache.putAndMoveToFirst(key, ret);

        return ret;
    }

    @Override
    public final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData moonrise$startWrite(
        final int chunkX, final int chunkZ, final CompoundTag compound
    ) throws IOException {
        if (compound == null) {
            return new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData(
                compound, ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE,
                null, null
            );
        }

        final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        final abomination.IRegionFile regionFile = this.getRegionFile(pos);  // Lmili - Configurable region file format

        // note: not required to keep regionfile loaded after this call, as the write param takes a regionfile as input
        // (and, the regionfile parameter is unused for writing until the write call)
        final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData writeData = ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile)regionFile).moonrise$startWrite(compound, pos);

        try { // Paper - implement RegionFileSizeException
        try {
            NbtIo.write(compound, writeData.output());
        } finally {
            writeData.output().close();
        }
        // Paper start - implement RegionFileSizeException
        } catch (final RegionFileSizeException ex) {
            // note: it's OK if close() is called, as close() here will not issue a write to the RegionFile
            // see startWrite
            final int maxSize = RegionFile.MAX_CHUNK_SIZE / (1024 * 1024);
            LOGGER.error("Chunk at (" + chunkX + "," + chunkZ + ") in regionfile '" + regionFile.getPath().toString() + "' exceeds max size of " + maxSize + "MiB, it has been deleted from disk.");
            return new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData(
                compound, ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE,
                null, null
            );
        }
        // Paper end - implement RegionFileSizeException

        return writeData;
    }

    @Override
    public final void moonrise$finishWrite(
        final int chunkX, final int chunkZ, final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData writeData
    ) throws IOException {
        final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        if (writeData.result() == ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.DELETE) {
            final abomination.IRegionFile regionFile = this.moonrise$getRegionFileIfExists(chunkX, chunkZ);  // Lmili - Configurable region file format
            if (regionFile != null) {
                regionFile.clear(pos);
            } // else: didn't exist

            return;
        }

        writeData.write().run(this.getRegionFile(pos)); // Lmili - Configurable region file format
    }

    @Override
    public final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData moonrise$readData(
        final int chunkX, final int chunkZ
    ) throws IOException {
        final abomination.IRegionFile regionFile = this.moonrise$getRegionFileIfExists(chunkX, chunkZ);  // Lmili - Configurable region file format

        // retrieve the count after reading under the regionfile lock, so that it matches the header the data was read with
        final int recalculateCount;
        final DataInputStream input;
        if (regionFile == null) {
            recalculateCount = 0;
            input = null;
        } else {
            synchronized (regionFile) {
                input = regionFile.getChunkDataInputStream(new ChunkPos(chunkX, chunkZ));
                recalculateCount = ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile)regionFile).moonrise$getRecalculateCount();
            }
        }

        if (input == null) {
            return new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData(
                ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.NO_DATA, null, null, recalculateCount
            );
        }

        final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData ret = new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData(
            ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.HAS_DATA, input, null, recalculateCount
        );

        if (!(input instanceof ca.spottedleaf.moonrise.patches.chunk_system.util.stream.ExternalChunkStreamMarker)) {
            // internal stream, which is fully read
            return ret;
        }

        final CompoundTag syncRead = this.moonrise$finishRead(chunkX, chunkZ, ret);

        if (syncRead == null) {
            // need to try again
            return this.moonrise$readData(chunkX, chunkZ);
        }

        return new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData(
            ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData.ReadResult.SYNC_READ, null, syncRead, recalculateCount
        );
    }

    // if the return value is null, then the caller needs to re-try with a new call to readData()
    @Override
    public final CompoundTag moonrise$finishRead(
        final int chunkX, final int chunkZ, final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.ReadData readData
    ) throws IOException {
        final CompoundTag ret;
        try {
            ret = ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser.nbtIoRead(readData.input()); // Paper - Optimize NBT reading/writing
        } finally {
            readData.input().close();
        }

        if (!ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.isChunkStorage(this.info)) {
            return ret;
        }

        final abomination.IRegionFile regionFile = this.moonrise$getRegionFileIfExists(chunkX, chunkZ); // Lmili - Configurable region file format
        if (regionFile == null || ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile)regionFile).moonrise$getRecalculateCount() != readData.recalculateCount()) {
            // header was recalculated (or the regionfile was removed), so the data may be stale
            return null;
        }

        final ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        final ChunkPos storedPos = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getChunkCoordinate(ret);
        if (storedPos.equals(pos)) {
            return ret;
        }

        LOGGER.error("Attempting to read chunk data at {} but got chunk data for {} instead! Attempting regionfile recalculation for regionfile {}", pos, storedPos, regionFile.getPath().toAbsolutePath());
        final Boolean recalc = ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile)regionFile).moonrise$tryRecalcHeader(readData.recalculateCount());
        if (recalc == null || recalc.booleanValue()) {
            // some other thread re-calculated or we re-calculated
            return null;
        }

        LOGGER.error("Can't recalculate regionfile header for regionfile {}", regionFile.getPath().toAbsolutePath());
        return ret;
    }
    // Paper end - rewrite chunk system
    // Lmili start - Configurable region file format
    public abomination.IRegionFile getRegionFile(final ChunkPos pos) throws IOException {  // Lmili - Configurable region file format
        return this.getRegionFile(pos, false);
    }
    // Lmili end

    public RegionFileStorage(final RegionStorageInfo info, final Path folder, final boolean sync) {
        this.folder = folder;
        this.sync = sync;
        this.info = info;
    }

    @org.jetbrains.annotations.Contract("_, false -> !null") private abomination.@Nullable IRegionFile getRegionFile(final ChunkPos pos, final boolean existingOnly) throws IOException { // CraftBukkit // Lmili - Configurable region file format
        // Paper start - rewrite chunk system
        if (existingOnly) {
            return this.moonrise$getRegionFileIfExists(pos.x(), pos.z());
        }
        synchronized (this) {
            final long key = ChunkPos.pack(pos.x() >> REGION_SHIFT, pos.z() >> REGION_SHIFT);

            abomination.IRegionFile ret = this.regionCache.getAndMoveToFirst(key);  // Lmili - Configurable region file format
            if (ret != null) {
                return ret;
            }

            final int cacheSize = io.papermc.paper.configuration.GlobalConfiguration.get() == null ? 256 : io.papermc.paper.configuration.GlobalConfiguration.get().misc.regionFileCacheSize; // Paper - Sanitise RegionFileCache and make configurable - Config not available during initial FileFixerUpper run

            if (this.regionCache.size() >= cacheSize) {
                this.regionCache.removeLast().close();
            }

            final Path regionPath = this.resolveRegionFileWithLegacyConversion(pos.x(), pos.z());

            this.createRegionFile(key);

            FileUtil.createDirectoriesSafe(this.folder);

            ret = this.createNew(this.info, regionPath, this.folder, this.sync);  // Lmili - Configurable region file format

            this.regionCache.putAndMoveToFirst(key, ret);

            return ret;
        }
        // Paper end - rewrite chunk system
    }

    public @Nullable CompoundTag read(final ChunkPos pos) throws IOException {
        // CraftBukkit start - SPIGOT-5680: There's no good reason to preemptively create files on read, save that for writing
        final abomination.IRegionFile region = this.getRegionFile(pos, true); // Lmili - Configurable region file format
        if (region == null) {
            return null;
        }
        // CraftBukkit end

        // Paper start - rewrite chunk system
        final CompoundTag serialisedChunkData;
        try (DataInputStream regionChunkInputStream = region.getChunkDataInputStream(pos)) {
            serialisedChunkData = regionChunkInputStream == null ? null : ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser.nbtIoRead(regionChunkInputStream);
        }

        if (serialisedChunkData == null || !ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.isChunkStorage(this.info)) {
            return serialisedChunkData;
        }

        final ChunkPos storedPos = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getChunkCoordinate(serialisedChunkData);
        if (storedPos.equals(pos)) {
            return serialisedChunkData;
        }

        final abomination.IRegionFile regionFile = this.getRegionFile(pos, true); // Lmili - Configurable region file format
        if (regionFile == null) {
            return serialisedChunkData;
        }

        LOGGER.error("Attempting to read chunk data at {} but got chunk data for {} instead! Attempting regionfile recalculation for regionfile {}", pos, storedPos, regionFile.getPath().toAbsolutePath());
        if (!((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile)regionFile).moonrise$recalculateHeader()) {
            LOGGER.error("Can't recalculate regionfile header for regionfile {}", regionFile.getPath().toAbsolutePath());
            return serialisedChunkData;
        }

        // re-read directly, as the recalculated header only points to data at the correct position
        try (final DataInputStream input = regionFile.getChunkDataInputStream(pos)) {
            return input == null ? null : ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser.nbtIoRead(input);
        }
        // Paper end - rewrite chunk system
    }

    public void scanChunk(final ChunkPos pos, final StreamTagVisitor scanner) throws IOException {
        // CraftBukkit start - SPIGOT-5680: There's no good reason to preemptively create files on read, save that for writing
        final abomination.IRegionFile region = this.getRegionFile(pos, true); // Lmili - Configurable region file format
        if (region == null) {
            return;
        }
        // CraftBukkit end

        try (DataInputStream regionChunkInputStream = region.getChunkDataInputStream(pos)) {
            if (regionChunkInputStream != null) {
                NbtIo.parse(regionChunkInputStream, scanner, NbtAccounter.unlimitedHeap());
            }
        }
    }

    public void write(final ChunkPos pos, final @Nullable CompoundTag value) throws IOException {
        // Paper start - rewrite chunk system
        // if the RegionFile doesn't exist, no point in deleting from it
        if (value == null && this.moonrise$getRegionFileIfExists(pos.x(), pos.z()) == null) {
            return;
        }
        // Paper end - rewrite chunk system
        if (!SharedConstants.DEBUG_DONT_SAVE_WORLD) {
            final abomination.IRegionFile region = this.getRegionFile(pos, value == null); // CraftBukkit // Paper - rewrite chunk system // Lmili - Configurable region file format
            // Paper start - rewrite chunk system
            if (region == null) {
                // if the RegionFile doesn't exist, no point in deleting from it
                return;
            }
            // Paper end - rewrite chunk system
            if (value == null) {
                region.clear(pos);
            } else {
                // Paper - Only write if successful
                DataOutputStream output = region.getChunkDataOutputStream(pos);
                try { // Paper - Only write if successful
                    NbtIo.write(value, output);
                    // Paper start - don't write garbage data to disk if writing serialization fails
                    output.close();
                } catch (final RegionFileSizeException ex) {
                    region.clear(pos);
                    final int maxSize = RegionFile.MAX_CHUNK_SIZE / (1024 * 1024);
                    LOGGER.error("Chunk at ({},{}) in regionfile '{}' exceeds max size of {}MiB, it has been deleted from disk.", pos.x(), pos.z(), region.getPath().toString(), maxSize);
                    // Paper end - don't write garbage data to disk if writing serialization fails
                }
            }
        }
    }

    @Override
    public void close() throws IOException {
        // Paper start - rewrite chunk system
        synchronized (this) {
            final ExceptionCollector<IOException> exceptionCollector = new ExceptionCollector<>();
            for (final abomination.IRegionFile regionFile : this.regionCache.values()) { // Lmili - Configurable region file format
                try {
                    regionFile.close();
                } catch (final IOException ex) {
                    exceptionCollector.add(ex);
                }
            }
            exceptionCollector.throwIfPresent();
        }
        // Paper end - rewrite chunk system
    }

    public void flush() throws IOException {
        // Paper start - rewrite chunk system
        synchronized (this) {
            final ExceptionCollector<IOException> exceptionCollector = new ExceptionCollector<>();
            for (final abomination.IRegionFile regionFile : this.regionCache.values()) { // Lmili - Configurable region file format
                try {
                    regionFile.flush();
                } catch (final IOException ex) {
                    exceptionCollector.add(ex);
                }
            }

            exceptionCollector.throwIfPresent();
        }
        // Paper end - rewrite chunk system
    }

    public RegionStorageInfo info() {
        return this.info;
    }

    // Paper start - don't write garbage data to disk if writing serialization fails
    public static final class RegionFileSizeException extends RuntimeException {

        public RegionFileSizeException(final String message) {
            super(message);
        }
    }
    // Paper end - don't write garbage data to disk if writing serialization fails
}
