package net.minecraft.world.level.chunk.storage;

import com.google.common.annotations.VisibleForTesting;
import com.mojang.logging.LogUtils;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

public class RegionFile implements AutoCloseable, ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile, abomination.IRegionFile { // Paper - rewrite chunk system // Lmili - Configurable region file format
    private static final Logger LOGGER = LogUtils.getLogger();
    public static final int MAX_CHUNK_SIZE = 500 * 1024 * 1024; // Paper - don't write garbage data to disk if writing serialization fails
    private static final int SECTOR_BYTES = 4096;
    @VisibleForTesting
    protected static final int SECTOR_INTS = 1024;
    private static final int CHUNK_HEADER_SIZE = 5;
    private static final int HEADER_OFFSET = 0;
    private static final ByteBuffer PADDING_BUFFER = ByteBuffer.allocateDirect(1);
    private static final String EXTERNAL_FILE_EXTENSION = ".mcc";
    private static final int EXTERNAL_STREAM_FLAG = 128;
    private static final int EXTERNAL_CHUNK_THRESHOLD = 256;
    private static final int CHUNK_NOT_PRESENT = 0;
    private final RegionStorageInfo info;
    private final Path path;
    private final FileChannel file;
    private final Path externalFileDir;
    private final RegionFileVersion version;
    private final ByteBuffer header = ByteBuffer.allocateDirect(8192);
    private final IntBuffer offsets;
    private final IntBuffer timestamps;
    @VisibleForTesting
    protected final RegionBitmap usedSectors = new RegionBitmap();

    // Paper start - rewrite chunk system
    // the header can only store sector counts up to this value, larger chunks must be stored externally
    private static final int MAX_INTERNAL_SECTORS = 255;

    private static final net.minecraft.nbt.CompoundTag EXTERNAL_STUB_COMPOUND = new net.minecraft.nbt.CompoundTag();

    private final java.util.concurrent.atomic.AtomicInteger recalculateCount = new java.util.concurrent.atomic.AtomicInteger();

    private static long roundToSectors(final long bytes) {
        return (bytes + 4095L) >>> 12;
    }

    private boolean canRecalcHeader() {
        // only chunk data has an embedded position and timestamp we can use to locate data
        return ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.isChunkStorage(this.info) && ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getRegionFileCoordinates(this.path) != null;
    }

    private int readFully(final ByteBuffer buffer, long position) throws IOException {
        int total = 0;
        while (buffer.hasRemaining()) {
            final int read = this.file.read(buffer, position);
            if (read < 0) {
                break;
            }
            total += read;
            position += read;
        }
        return total;
    }

    private int readLength(final long sector) throws IOException {
        final ByteBuffer length = ByteBuffer.allocate(4);
        if (4 != this.readFully(length, sector * 4096L)) {
            return -1;
        }

        return length.getInt(0);
    }

    // returns null if the data is not valid, or EXTERNAL_STUB_COMPOUND if the data is a stub for an external chunk
    private net.minecraft.nbt.@Nullable CompoundTag attemptRead(final long sector, final int chunkDataLength, final long fileLength) {
        try {
            if (chunkDataLength <= 0) {
                return null;
            }

            final long offset = sector * 4096L + 4L; // skip length field

            if ((offset + chunkDataLength) > fileLength) {
                return null;
            }

            final ByteBuffer chunkData = ByteBuffer.allocate(chunkDataLength);
            if (chunkDataLength != this.readFully(chunkData, offset)) {
                return null;
            }

            chunkData.flip();

            final byte compressionType = chunkData.get();
            if (isExternalStreamChunk(compressionType)) {
                return EXTERNAL_STUB_COMPOUND;
            }

            final RegionFileVersion compression = RegionFileVersion.fromId(compressionType);
            if (compression == null) {
                return null;
            }

            try (final DataInputStream input = new DataInputStream(compression.wrap(createStream(chunkData, chunkData.remaining())))) {
                return ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser.nbtIoRead(input);
            }
        } catch (final Exception ex) {
            return null;
        }
    }

    // moves internal chunk data which is too large to be referenced by the header to its external file,
    // returns the compression type of the data or null if the move failed
    private @Nullable RegionFileVersion moveToExternalFile(final ChunkPos pos, final int sectorOffset, final int rawLength) {
        final Path externalFile = this.getExternalChunkPath(pos);
        try {
            // skip length field
            final ByteBuffer chunkData = ByteBuffer.allocate(rawLength - 4);
            if (chunkData.remaining() != this.readFully(chunkData, sectorOffset * 4096L + 4L)) {
                throw new IOException("Unexpected end of file");
            }
            chunkData.flip();

            final RegionFileVersion compression = RegionFileVersion.fromId(chunkData.get());

            final Path tmp = Files.createTempFile(this.externalFileDir, "tmp", null);
            try {
                try (final FileChannel out = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    while (chunkData.hasRemaining()) {
                        out.write(chunkData);
                    }
                    out.force(true);
                }
                Files.move(tmp, externalFile, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }

            return compression;
        } catch (final IOException ex) {
            LOGGER.error("Failed to move oversized chunk data for local chunk ({},{}) in regionfile {} to external file {}", pos.x() & 31, pos.z() & 31, this.path.toAbsolutePath(), externalFile.toAbsolutePath(), ex);
            return null;
        }
    }

    private synchronized void backupRegionFile() {
        final Path backup = this.path.resolveSibling(this.path.getFileName() + "." + Long.toUnsignedString(java.util.concurrent.ThreadLocalRandom.current().nextLong()) + ".backup");
        try {
            this.file.force(true);
            LOGGER.warn("Backing up regionfile \"{}\" to {}", this.path.toAbsolutePath(), backup.toAbsolutePath());
            Files.copy(this.path, backup, StandardCopyOption.COPY_ATTRIBUTES);
            LOGGER.warn("Backed up the regionfile to {}", backup.toAbsolutePath());
        } catch (final IOException ex) {
            LOGGER.error("Failed to backup to {}", backup.toAbsolutePath(), ex);
        }
    }

    private void setUsedSectors(final java.util.BitSet allocated) {
        this.usedSectors.free(0, Integer.MAX_VALUE);
        for (int start = allocated.nextSetBit(0); start >= 0;) {
            final int end = allocated.nextClearBit(start);
            this.usedSectors.force(start, end - start);
            start = allocated.nextSetBit(end);
        }
    }

    @Override
    public final int moonrise$getRecalculateCount() {
        return this.recalculateCount.get();
    }

    @Override
    public final @Nullable Boolean moonrise$tryRecalcHeader(final int expectedRecalcCount) throws IOException {
        if (!this.canRecalcHeader()) {
            return Boolean.FALSE;
        }

        synchronized (this) {
            if (this.recalculateCount.get() != expectedRecalcCount) {
                return null;
            }

            return Boolean.valueOf(this.moonrise$recalculateHeader());
        }
    }

    // Lmili start - Configurable region file format
    @Override
    public boolean recalculateHeader() throws IOException {
        return this.moonrise$recalculateHeader();
    }
    // Lmili end - Configurable region file format

    /*
     * Instead of trying to relocate the chunk, which seems to never
     * be the correct choice, so we end up duplicating or swapping chunks,
     * we instead drop the current regionfile header and recalculate -
     * hoping that at least then we don't swap chunks, and maybe recover
     * them all.
     */
    @Override
    public final boolean moonrise$recalculateHeader() throws IOException {
        if (!this.canRecalcHeader()) {
            return false;
        }

        final ChunkPos regionPos = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getRegionFileCoordinates(this.path);

        synchronized (this) {
            this.recalculateCount.getAndIncrement();

            LOGGER.warn("Corrupt regionfile header detected! Attempting to re-calculate header offsets for regionfile {}", this.path.toAbsolutePath(), new Throwable());

            // try to backup file so maybe it could be sent to us for further investigation
            this.backupRegionFile();

            final boolean[] hasInternal = new boolean[32 * 32];
            final long[] saveTimes = new long[32 * 32];
            final int[] rawLengths = new int[32 * 32]; // length of chunk data including 4 byte length field, bytes
            final int[] sectorOffsets = new int[32 * 32]; // in sectors

            final long fileLength = this.file.size();
            final long totalSectors = roundToSectors(fileLength);

            // search the regionfile from start to finish for the most up-to-date chunk data
            for (long i = 2, maxSector = Math.min((long)(Integer.MAX_VALUE >>> 8), totalSectors); i < maxSector; ++i) { // first two sectors are header, skip
                final int chunkDataLength = this.readLength(i);
                final net.minecraft.nbt.CompoundTag compound = this.attemptRead(i, chunkDataLength, fileLength);
                if (compound == null || compound == EXTERNAL_STUB_COMPOUND) {
                    continue;
                }

                // the data is valid, so skip over it for the next iteration
                final int rawLength = chunkDataLength + 4;
                final long sector = i;
                i += roundToSectors(rawLength) - 1L;

                final ChunkPos chunkPos = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getChunkCoordinate(compound);
                if (!ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.inSameRegionFile(regionPos, chunkPos)) {
                    LOGGER.error("Ignoring absolute chunk {} in regionfile as it is not contained in the bounds of the regionfile '{}'. It should be in regionfile ({},{})", chunkPos, this.path.toAbsolutePath(), chunkPos.x() >> 5, chunkPos.z() >> 5);
                    continue;
                }

                final int location = (chunkPos.x() & 31) | ((chunkPos.z() & 31) << 5);
                final long saveTime = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getLastWorldSaveTime(compound);

                if (hasInternal[location] && saveTimes[location] > saveTime) {
                    continue; // don't overwrite newer data
                }

                hasInternal[location] = true;
                saveTimes[location] = saveTime;
                rawLengths[location] = rawLength;
                sectorOffsets[location] = (int)sector;
            }

            // now search external chunk data, which is newer if its save time is greater than the internal data
            final boolean[] useExternal = new boolean[32 * 32];
            final RegionFileVersion[] externalCompressionTypes = new RegionFileVersion[32 * 32];

            // only check the external files that could belong to this regionfile, so that the work is bounded
            // regardless of how many files are in the directory
            for (int location = 0; location < 32 * 32; ++location) {
                final ChunkPos externalPos = new ChunkPos(regionPos.x() | (location & 31), regionPos.z() | (location >>> 5));
                final Path externalFile = this.getExternalChunkPath(externalPos);
                if (!Files.isRegularFile(externalFile)) {
                    continue;
                }

                final byte[] chunkData;
                try {
                    chunkData = Files.readAllBytes(externalFile);
                } catch (final Exception ex) {
                    LOGGER.error("Failed to read external chunk data in file {}, data will be lost", externalFile.toAbsolutePath(), ex);
                    continue;
                }

                // the compression type is stored in the regionfile, so we need to try all of them
                net.minecraft.nbt.CompoundTag compound = null;
                RegionFileVersion compression = null;
                for (final RegionFileVersion compressionType : RegionFileVersion.VERSIONS.values()) {
                    final net.minecraft.nbt.CompoundTag read;
                    try (final DataInputStream input = new DataInputStream(compressionType.wrap(new ByteArrayInputStream(chunkData)))) {
                        read = ca.spottedleaf.moonrise.patches.nbt_rw.FastNBTParser.nbtIoRead(input);
                    } catch (final Exception ex) {
                        continue;
                    }
                    compound = read;
                    compression = compressionType;
                    break;
                }

                if (compound == null) {
                    LOGGER.error("Failed to read external chunk data in file {}, it's corrupt. Its data will be lost", externalFile.toAbsolutePath());
                    continue;
                }

                final ChunkPos storedPos = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getChunkCoordinate(compound);
                if (!storedPos.equals(externalPos)) {
                    LOGGER.error("Can't use external chunk stored in {}, got absolute chunkpos: {}, expected {}", externalFile.toAbsolutePath(), storedPos, externalPos);
                    continue;
                }

                if (!hasInternal[location] || ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.getLastWorldSaveTime(compound) > saveTimes[location]) {
                    useExternal[location] = true;
                    externalCompressionTypes[location] = compression;
                }
            }

            // now we need to calculate a new offset header

            final int[] calculatedOffsets = new int[32 * 32];
            final java.util.BitSet newSectorAllocations = new java.util.BitSet();
            newSectorAllocations.set(0, 2); // make space for header

            // allocate sectors for internal chunks
            for (int location = 0; location < 32 * 32; ++location) {
                if (useExternal[location] || !hasInternal[location]) {
                    continue;
                }

                final int sectorOffset = sectorOffsets[location];
                final int sectorLength = (int)roundToSectors(rawLengths[location]);

                if (sectorLength > MAX_INTERNAL_SECTORS) {
                    // cannot be referenced by the header, so store it externally like Vanilla would
                    final ChunkPos pos = new ChunkPos(regionPos.x() | (location & 31), regionPos.z() | (location >>> 5));
                    final RegionFileVersion compression = this.moveToExternalFile(pos, sectorOffset, rawLengths[location]);
                    if (compression != null) {
                        LOGGER.warn("Moved oversized data for local chunk ({},{}) in regionfile {} to external file", location & 31, location >>> 5, this.path.toAbsolutePath());
                        useExternal[location] = true;
                        externalCompressionTypes[location] = compression;
                    } // else: chunk will be regenerated
                    continue;
                }

                if (ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.tryAllocate(newSectorAllocations, sectorOffset, sectorLength)) {
                    calculatedOffsets[location] = this.packSectorOffset(sectorOffset, sectorLength);
                } else {
                    LOGGER.error("Failed to allocate space for local chunk (overlapping data??) at ({},{}) in regionfile {}, chunk will be regenerated", location & 31, location >>> 5, this.path.toAbsolutePath());
                }
            }

            // allocate sectors for external chunk stubs
            for (int location = 0; location < 32 * 32; ++location) {
                if (!useExternal[location]) {
                    continue;
                }

                final int sectorOffset = ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.allocate(newSectorAllocations, 1);

                final ByteBuffer stub = ByteBuffer.allocate(5);
                stub.putInt(1);
                stub.put((byte)(externalCompressionTypes[location].getId() | EXTERNAL_STREAM_FLAG));
                stub.flip();

                try {
                    this.file.write(stub, sectorOffset * 4096L);
                    // only allocate in the new offsets if the write succeeds
                    calculatedOffsets[location] = this.packSectorOffset(sectorOffset, 1);
                } catch (final IOException ex) {
                    newSectorAllocations.clear(sectorOffset);
                    LOGGER.error("Failed to write new external chunk stub, local chunk at ({},{}) in regionfile {} will be regenerated", location & 31, location >>> 5, this.path.toAbsolutePath(), ex);
                }
            }

            this.setUsedSectors(newSectorAllocations);

            // print a summary of the chunks that got changed

            LOGGER.info("Starting summary of changes for regionfile {}", this.path.toAbsolutePath());

            for (int location = 0; location < 32 * 32; ++location) {
                final int oldOffset = this.offsets.get(location);
                final int newOffset = calculatedOffsets[location];

                if (oldOffset == newOffset) {
                    continue;
                }

                this.offsets.put(location, newOffset); // overwrite incorrect offset

                if (oldOffset == 0) {
                    LOGGER.info("Found missing data for local chunk ({},{}) in regionfile {}", location & 31, location >>> 5, this.path.toAbsolutePath());
                } else if (newOffset == 0) {
                    LOGGER.warn("Data for local chunk ({},{}) could not be recovered in regionfile {}, it will be regenerated", location & 31, location >>> 5, this.path.toAbsolutePath());
                } else {
                    LOGGER.info("Local chunk ({},{}) changed to point to newer data or correct chunk in regionfile {}", location & 31, location >>> 5, this.path.toAbsolutePath());
                }
            }

            LOGGER.info("End of change summary for regionfile {}", this.path.toAbsolutePath());

            // the timestamp header is not used, so simply write a valid timestamp for valid chunks
            final int timestamp = getTimestamp();
            for (int location = 0; location < 32 * 32; ++location) {
                this.timestamps.put(location, calculatedOffsets[location] != 0 ? timestamp : 0);
            }

            // write new header
            try {
                this.writeHeader();
                this.file.force(true);
                LOGGER.info("Successfully wrote new header to disk for regionfile {}", this.path.toAbsolutePath());
            } catch (final IOException ex) {
                LOGGER.error("Failed to write new header to disk for regionfile {}", this.path.toAbsolutePath(), ex);
            }
        }

        return true;
    }

    @Override
    public final ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData moonrise$startWrite(final net.minecraft.nbt.CompoundTag data, final ChunkPos pos) throws IOException {
        final RegionFile.ChunkBuffer buffer = ((RegionFile)(Object)this).new ChunkBuffer(pos);
        ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemChunkBuffer)buffer).moonrise$setWriteOnClose(false);

        final DataOutputStream out = new DataOutputStream(this.version.wrap(buffer));

        return new ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData(
            data, ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionDataController.WriteData.WriteResult.WRITE,
            out, ((ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemChunkBuffer)buffer)::moonrise$write
        );
    }
    // Paper end - rewrite chunk system

    public RegionFile(final RegionStorageInfo info, final Path path, final Path externalFileDir, final boolean sync) throws IOException {
        this(info, path, externalFileDir, RegionFileVersion.getSelected(), sync);
    }

    public RegionFile(final RegionStorageInfo info, final Path path, final Path externalFileDir, final RegionFileVersion version, final boolean sync) throws IOException {
        this.info = info;
        this.path = path;
        this.version = version;
        this.initOversizedState(); // Lmili - Configurable region file format
        if (!Files.isDirectory(externalFileDir)) {
            throw new IllegalArgumentException("Expected directory, got " + externalFileDir.toAbsolutePath());
        }

        this.externalFileDir = externalFileDir;
        this.offsets = this.header.asIntBuffer();
        this.offsets.limit(1024);
        this.header.position(4096);
        this.timestamps = this.header.asIntBuffer();
        if (sync) {
            this.file = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DSYNC);
        } else {
            this.file = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        }

        this.usedSectors.force(0, 2);
        this.header.position(0);
        int readHeaderBytes = this.file.read(this.header, 0L);
        if (readHeaderBytes != -1) {
            if (readHeaderBytes != 8192) {
                LOGGER.warn("Region file {} has truncated header: {}", path, readHeaderBytes);
            }

            long size = Files.size(path);

            // Paper start - rewrite chunk system
            final boolean canRecalc = this.canRecalcHeader();
            final java.util.BitSet allocated = new java.util.BitSet();
            allocated.set(0, 2); // header
            boolean needsRecalc = false;
            boolean hasBackedUp = false;
            // Paper end - rewrite chunk system
            for (int i = 0; i < 1024; i++) {
                int offset = this.offsets.get(i);
                if (offset != 0) {
                    int sectorNumber = getSectorNumber(offset);
                    int numSectors = getNumSectors(offset);
                    // Spigot start
                    if (numSectors == 255) {
                        // We're maxed out, so we need to read the proper length from the section
                        ByteBuffer realLen = ByteBuffer.allocate(4);
                        this.file.read(realLen, sectorNumber * 4096L);
                        numSectors = sizeToSectors(realLen.getInt(0) + 4);
                    }
                    // Spigot end
                    if (sectorNumber < 2) {
                        LOGGER.warn("Region file {} has invalid sector at index: {}; sector {} overlaps with header", path, i, sectorNumber);
                        //this.offsets.put(i, 0); // Paper - rewrite chunk system; keep the entry in the header for the change summary
                    } else if (numSectors == 0) {
                        LOGGER.warn("Region file {} has an invalid sector at index: {}; size has to be > 0", path, i);
                        //this.offsets.put(i, 0); // Paper - rewrite chunk system; keep the entry in the header for the change summary
                    } else if (sectorNumber * 4096L > size) {
                        LOGGER.warn("Region file {} has an invalid sector at index: {}; sector {} is out of bounds", path, i, sectorNumber);
                        //this.offsets.put(i, 0); // Paper - rewrite chunk system; keep the entry in the header for the change summary
                    } else {
                        //this.usedSectors.force(sectorNumber, numSectors); // Paper - rewrite chunk system; allocated below, so that overlapping allocations can be detected
                    }
                    // Paper start - rewrite chunk system
                    final boolean invalid = sectorNumber < 2 || numSectors <= 0 || ((long)sectorNumber * 4096L) > size; // Paper - Spigot oversized chunk compat; <= 0 rather than == 0, as the Spigot sector count is negative for a corrupt length
                    if (!invalid && ca.spottedleaf.moonrise.patches.chunk_system.storage.RegionFileRecovery.tryAllocate(allocated, sectorNumber, numSectors)) {
                        continue;
                    }

                    if (!invalid) {
                        LOGGER.error("Overlapping allocation by local chunk ({},{}) in regionfile {}", i & 31, i >>> 5, this.path.toAbsolutePath());
                    } else {
                        LOGGER.error("Invalid allocation by local chunk ({},{}) in regionfile {}: sector {}, length {} sectors, file size {} bytes", i & 31, i >>> 5, this.path.toAbsolutePath(), sectorNumber, numSectors, size);
                    }

                    if (canRecalc) {
                        needsRecalc = true;
                        continue;
                    }

                    LOGGER.error("Detected invalid header for regionfile {}! Cannot recalculate, removing local chunk ({},{}) from header",
                        this.path.toAbsolutePath(), i & 31, i >>> 5);
                    if (!hasBackedUp) {
                        hasBackedUp = true;
                        this.backupRegionFile();
                    }
                    this.timestamps.put(i, 0); // be consistent, delete the timestamp too
                    this.offsets.put(i, 0); // delete the entry from header
                    // Paper end - rewrite chunk system
                }
            }
            // Paper start - rewrite chunk system
            this.setUsedSectors(allocated);

            if (needsRecalc) {
                LOGGER.error("Recalculating regionfile {}, header gave erroneous offsets & locations", this.path.toAbsolutePath());
                try {
                    this.moonrise$recalculateHeader();
                } catch (final IOException | RuntimeException ex) {
                    try {
                        this.file.close();
                    } catch (final IOException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    throw ex;
                }
            } else if (hasBackedUp) {
                // persist removed entries, otherwise every open of the regionfile would detect and back them up again
                try {
                    this.writeHeader();
                    this.file.force(true);
                } catch (final IOException ex) {
                    LOGGER.error("Failed to write new header to disk for regionfile {}", this.path.toAbsolutePath(), ex);
                }
            }
            // Paper end - rewrite chunk system
        }
    }

    public Path getPath() {
        return this.path;
    }

    private Path getExternalChunkPath(final ChunkPos pos) {
        String externalFileName = "c." + pos.x() + "." + pos.z() + ".mcc";
        return this.externalFileDir.resolve(externalFileName);
    }

    // Paper start - rewrite chunk system
    public synchronized @Nullable DataInputStream getChunkDataInputStream(final ChunkPos pos) throws IOException {
        return this.getChunkDataInputStream(pos, true);
    }

    private @Nullable DataInputStream recalculateAndRetry(final ChunkPos pos, final boolean allowRecalc) throws IOException {
        if (allowRecalc && this.moonrise$recalculateHeader()) {
            return this.getChunkDataInputStream(pos, false);
        }
        return null;
    }
    // Paper end - rewrite chunk system

    private synchronized @Nullable DataInputStream getChunkDataInputStream(final ChunkPos pos, final boolean allowRecalc) throws IOException { // Paper - rewrite chunk system
        int offset = this.getOffset(pos);
        if (offset == 0) {
            return null;
        }

        int sectorNumber = getSectorNumber(offset);
        int numSectors = getNumSectors(offset);
        // Spigot start
        if (numSectors == 255) {
            ByteBuffer realLen = ByteBuffer.allocate(4);
            this.file.read(realLen, sectorNumber * 4096L);
            numSectors = sizeToSectors(realLen.getInt(0) + 4);
        }
        // Spigot end
        int sectorsLength = numSectors * 4096;
        ByteBuffer buffer = ByteBuffer.allocate(sectorsLength);
        this.file.read(buffer, sectorNumber * 4096L); // Paper - rewrite chunk system; avoid overflow
        buffer.flip();
        if (buffer.remaining() < 5) {
            LOGGER.error("Chunk {} in {} header is truncated: expected {} but read {}", pos, this.path.toAbsolutePath(), sectorsLength, buffer.remaining()); // Paper - rewrite chunk system
            return this.recalculateAndRetry(pos, allowRecalc); // Paper - rewrite chunk system
        }

        int length = buffer.getInt();
        byte versionId = buffer.get();
        if (length == 0) {
            LOGGER.warn("Chunk {} in {} is allocated, but stream is missing", pos, this.path.toAbsolutePath()); // Paper - rewrite chunk system
            return this.recalculateAndRetry(pos, allowRecalc); // Paper - rewrite chunk system
        }

        int streamLength = length - 1;
        if (isExternalStreamChunk(versionId)) {
            if (streamLength != 0) {
                LOGGER.warn("Chunk {} in {} has both internal and external streams", pos, this.path.toAbsolutePath()); // Paper - rewrite chunk system
                // Paper start - rewrite chunk system
                if (allowRecalc && this.moonrise$recalculateHeader()) {
                    return this.getChunkDataInputStream(pos, false);
                }
                // Paper end - rewrite chunk system
            }

            // Paper start - rewrite chunk system
            final DataInputStream ret = this.createExternalChunkInputStream(pos, getExternalChunkVersion(versionId));
            return ret != null ? ret : this.recalculateAndRetry(pos, allowRecalc);
            // Paper end - rewrite chunk system
        } else if (streamLength > buffer.remaining()) {
            LOGGER.error("Chunk {} in {} stream is truncated: expected {} but read {}", pos, this.path.toAbsolutePath(), streamLength, buffer.remaining()); // Paper - rewrite chunk system
            return this.recalculateAndRetry(pos, allowRecalc); // Paper - rewrite chunk system
        } else if (streamLength < 0) {
            LOGGER.error("Declared size {} of chunk {} in {} is negative", length, pos, this.path.toAbsolutePath()); // Paper - rewrite chunk system
            return this.recalculateAndRetry(pos, allowRecalc); // Paper - rewrite chunk system
        } else {
            JvmProfiler.INSTANCE.onRegionFileRead(this.info, pos, this.version, streamLength);
            // Paper start - rewrite chunk system
            final DataInputStream ret = this.createChunkInputStream(pos, versionId, createStream(buffer, streamLength));
            // do not recalculate for custom compression, as the data is likely valid but unsupported
            return ret != null || versionId == RegionFileVersion.VERSION_CUSTOM.getId() ? ret : this.recalculateAndRetry(pos, allowRecalc);
            // Paper end - rewrite chunk system
        }
    }

    private static int getTimestamp() {
        return (int)(Util.getEpochMillis() / 1000L);
    }

    private static boolean isExternalStreamChunk(final byte version) {
        return (version & EXTERNAL_STREAM_FLAG) != 0;
    }

    private static byte getExternalChunkVersion(final byte version) {
        return (byte)(version & ~EXTERNAL_STREAM_FLAG);
    }

    private @Nullable DataInputStream createChunkInputStream(final ChunkPos pos, final byte versionId, final InputStream chunkStream) throws IOException {
        RegionFileVersion version = RegionFileVersion.fromId(versionId);
        if (version == RegionFileVersion.VERSION_CUSTOM) {
            String type = new DataInputStream(chunkStream).readUTF();
            Identifier id = Identifier.tryParse(type);
            if (id != null) {
                LOGGER.error("Unrecognized custom compression {}", id);
                return null;
            } else {
                LOGGER.error("Invalid custom compression id {}", type);
                return null;
            }
        } else if (version == null) {
            LOGGER.error("Chunk {} has invalid chunk stream version {}", pos, versionId);
            return null;
        } else {
            return new DataInputStream(version.wrap(chunkStream));
        }
    }

    private @Nullable DataInputStream createExternalChunkInputStream(final ChunkPos pos, final byte versionId) throws IOException {
        // Paper start - rewrite chunk system
        final DataInputStream is = this.createExternalChunkInputStream0(pos, versionId);
        if (is == null) {
            return is;
        }
        return new ca.spottedleaf.moonrise.patches.chunk_system.util.stream.ExternalChunkStreamMarker(is);
    }
    private @Nullable DataInputStream createExternalChunkInputStream0(final ChunkPos pos, final byte versionId) throws IOException {
        // Paper end - rewrite chunk system
        Path externalFile = this.getExternalChunkPath(pos);
        if (!Files.isRegularFile(externalFile)) {
            LOGGER.error("External chunk path {} is not file", externalFile);
            return null;
        } else {
            return this.createChunkInputStream(pos, versionId, Files.newInputStream(externalFile));
        }
    }

    private static ByteArrayInputStream createStream(final ByteBuffer buffer, final int length) {
        return new ByteArrayInputStream(buffer.array(), buffer.position(), length);
    }

    private int packSectorOffset(final int index, final int size) {
        return index << 8 | size;
    }

    private static int getNumSectors(final int offset) {
        return offset & 0xFF;
    }

    private static int getSectorNumber(final int offset) {
        return offset >> 8 & 16777215;
    }

    private static int sizeToSectors(final int size) {
        return (size + 4096 - 1) / 4096;
    }

    public synchronized boolean doesChunkExist(final ChunkPos pos) { // Paper - rewrite chunk system; avoid reading the header during recalculation
        int offset = this.getOffset(pos);
        if (offset == 0) {
            return false;
        }

        int sectorNumber = getSectorNumber(offset);
        int numSectors = getNumSectors(offset);
        ByteBuffer streamHeader = ByteBuffer.allocate(5);

        try {
            this.file.read(streamHeader, sectorNumber * 4096L); // Paper - rewrite chunk system; avoid overflow
            streamHeader.flip();
            if (streamHeader.remaining() != 5) {
                return false;
            }

            int length = streamHeader.getInt();
            byte versionId = streamHeader.get();
            if (isExternalStreamChunk(versionId)) {
                if (!RegionFileVersion.isValidVersion(getExternalChunkVersion(versionId))) {
                    return false;
                }

                if (!Files.isRegularFile(this.getExternalChunkPath(pos))) {
                    return false;
                }
            } else {
                if (!RegionFileVersion.isValidVersion(versionId)) {
                    return false;
                }

                if (length == 0) {
                    return false;
                }

                int streamLength = length - 1;
                if (streamLength < 0 || streamLength > 4096 * numSectors) {
                    return false;
                }
            }

            return true;
        } catch (IOException e) {
            com.destroystokyo.paper.exception.ServerInternalException.reportInternalException(e); // Paper - ServerExceptionEvent
            return false;
        }
    }

    public DataOutputStream getChunkDataOutputStream(final ChunkPos pos) throws IOException {
        return new DataOutputStream(this.version.wrap(new RegionFile.ChunkBuffer(pos)));
    }

    public void flush() throws IOException {
        this.file.force(true);
    }

    public synchronized void clear(final ChunkPos pos) throws IOException { // Paper - rewrite chunk system; synchronize header modification
        int offsetIndex = getOffsetIndex(pos);
        int offset = this.offsets.get(offsetIndex);
        if (offset != 0) {
            this.offsets.put(offsetIndex, 0);
            this.timestamps.put(offsetIndex, getTimestamp());
            this.writeHeader();
            Files.deleteIfExists(this.getExternalChunkPath(pos));
            this.usedSectors.free(getSectorNumber(offset), getNumSectors(offset));
        }
    }

    public synchronized void write(final ChunkPos pos, final ByteBuffer data) throws IOException { // Lmili - Configurable region file format
        int offsetIndex = getOffsetIndex(pos);
        int offset = this.offsets.get(offsetIndex);
        int sectorNumber = getSectorNumber(offset);
        int currentSectorCount = getNumSectors(offset);
        int dataSize = data.remaining();
        int sectorsNeeded = sizeToSectors(dataSize);
        int newSectorNumber;
        RegionFile.CommitOp commitOp;
        if (sectorsNeeded >= 256) {
            Path externalChunkPath = this.getExternalChunkPath(pos);
            LOGGER.warn("Saving oversized chunk {} ({} bytes} to external file {}", pos, dataSize, externalChunkPath);
            sectorsNeeded = 1;
            newSectorNumber = this.usedSectors.allocate(sectorsNeeded);
            commitOp = this.writeToExternalFile(externalChunkPath, data);
            ByteBuffer stub = this.createExternalStub();
            this.file.write(stub, newSectorNumber * 4096);
        } else {
            newSectorNumber = this.usedSectors.allocate(sectorsNeeded);
            commitOp = () -> Files.deleteIfExists(this.getExternalChunkPath(pos));
            this.file.write(data, newSectorNumber * 4096);
        }

        this.offsets.put(offsetIndex, this.packSectorOffset(newSectorNumber, sectorsNeeded));
        this.timestamps.put(offsetIndex, getTimestamp());
        this.writeHeader();
        commitOp.run();
        if (sectorNumber != 0) {
            this.usedSectors.free(sectorNumber, currentSectorCount);
        }
    }

    private ByteBuffer createExternalStub() {
        ByteBuffer stub = ByteBuffer.allocate(5);
        stub.putInt(1);
        stub.put((byte)(this.version.getId() | EXTERNAL_STREAM_FLAG));
        stub.flip();
        return stub;
    }

    private RegionFile.CommitOp writeToExternalFile(final Path path, final ByteBuffer data) throws IOException {
        Path tmpPath = Files.createTempFile(this.externalFileDir, "tmp", null);

        try (FileChannel extFile = FileChannel.open(tmpPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            data.position(5);
            extFile.write(data);
            // Paper start - ServerExceptionEvent
        } catch (Throwable throwable) {
            com.destroystokyo.paper.exception.ServerInternalException.reportInternalException(throwable);
            throw throwable;
            // Paper end - ServerExceptionEvent
        }

        return () -> Files.move(tmpPath, path, StandardCopyOption.REPLACE_EXISTING);
    }

    private void writeHeader() throws IOException {
        this.header.position(0);
        this.file.write(this.header, 0L);
    }

    private int getOffset(final ChunkPos pos) {
        return this.offsets.get(getOffsetIndex(pos));
    }

    public synchronized boolean hasChunk(final ChunkPos pos) { // Paper - rewrite chunk system; avoid reading the header during recalculation
        return this.getOffset(pos) != 0;
    }

    private static int getOffsetIndex(final ChunkPos pos) {
        return pos.getRegionLocalX() + pos.getRegionLocalZ() * 32;
    }

    @Override
    public synchronized void close() throws IOException { // Paper - rewrite chunk system; prevent closing the file during recalculation
        try {
            this.padToFullSector();
        } finally {
            try {
                this.file.force(true);
            } finally {
                this.file.close();
            }
        }
    }

    private void padToFullSector() throws IOException {
        int fileSize = (int)this.file.size();
        int paddedSize = sizeToSectors(fileSize) * 4096;
        if (fileSize != paddedSize) {
            ByteBuffer padding = PADDING_BUFFER.duplicate();
            padding.position(0);
            this.file.write(padding, paddedSize - 1);
        }
    }

    private class ChunkBuffer extends ByteArrayOutputStream implements ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemChunkBuffer { // Paper - rewrite chunk system
        private final ChunkPos pos;

        // Paper start - rewrite chunk system
        private boolean writeOnClose = true;

        @Override
        public final boolean moonrise$getWriteOnClose() {
            return this.writeOnClose;
        }

        @Override
        public final void moonrise$setWriteOnClose(final boolean value) {
            this.writeOnClose = value;
        }

        @Override
        public final void moonrise$write(final abomination.IRegionFile regionFile) throws IOException { // Lmili - Configurable region file format
            regionFile.write(this.pos, ByteBuffer.wrap(this.buf, 0, this.count));
        }
        // Paper end - rewrite chunk system

        public ChunkBuffer(final ChunkPos pos) {
            super(8096);
            super.write(0);
            super.write(0);
            super.write(0);
            super.write(0);
            super.write(RegionFile.this.version.getId());
            this.pos = pos;
        }

        // Paper start - don't write garbage data to disk if writing serialization fails
        @Override
        public void write(final int b) {
            if (this.count > MAX_CHUNK_SIZE) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large: " + this.count);
            }
            super.write(b);
        }

        @Override
        public void write(final byte[] b, final int off, final int len) {
            if (this.count + len > MAX_CHUNK_SIZE) {
                throw new RegionFileStorage.RegionFileSizeException("Region file too large: " + (this.count + len));
            }
            super.write(b, off, len);
        }
        // Paper end - don't write garbage data to disk if writing serialization fails

        @Override
        public void close() throws IOException {
            ByteBuffer result = ByteBuffer.wrap(this.buf, 0, this.count);
            int streamLength = this.count - 5 + 1;
            JvmProfiler.INSTANCE.onRegionFileWrite(RegionFile.this.info, this.pos, RegionFile.this.version, streamLength);
            result.putInt(0, streamLength);
            if (this.writeOnClose) { RegionFile.this.write(this.pos, result); } // Paper - rewrite chunk system
        }
    }

    private interface CommitOp {
        void run() throws IOException;
    }

    // Paper start
    private final byte[] oversized = new byte[1024];
    private int oversizedCount;

    private synchronized void initOversizedState() throws IOException {
        Path metaFile = getOversizedMetaFile();
        if (Files.exists(metaFile)) {
            final byte[] read = Files.readAllBytes(metaFile);
            System.arraycopy(read, 0, oversized, 0, oversized.length);
            for (byte temp : oversized) {
                oversizedCount += temp;
            }
        }
    }

    private static int getChunkIndex(int x, int z) {
        return (x & 31) + (z & 31) * 32;
    }

    public synchronized boolean isOversized(int x, int z) { // Lmili - Configurable region file format
        return this.oversized[getChunkIndex(x, z)] == 1;
    }

    public synchronized void setOversized(int x, int z, boolean oversized) throws IOException { // Lmili - Configurable region file format
        final int offset = getChunkIndex(x, z);
        boolean previous = this.oversized[offset] == 1;
        this.oversized[offset] = (byte) (oversized ? 1 : 0);
        if (!previous && oversized) {
            oversizedCount++;
        } else if (!oversized && previous) {
            oversizedCount--;
        }
        if (previous && !oversized) {
            Path oversizedFile = getOversizedFile(x, z);
            if (Files.exists(oversizedFile)) {
                Files.delete(oversizedFile);
            }
        }
        if (oversizedCount > 0) {
            if (previous != oversized) {
                writeOversizedMeta();
            }
        } else if (previous) {
            Path oversizedMetaFile = getOversizedMetaFile();
            if (Files.exists(oversizedMetaFile)) {
                Files.delete(oversizedMetaFile);
            }
        }
    }

    private void writeOversizedMeta() throws IOException {
        Files.write(this.getOversizedMetaFile(), this.oversized);
    }

    private Path getOversizedMetaFile() {
        return this.path.getParent().resolve(this.path.getFileName().toString().replaceAll("\\.mca$", "") + ".oversized.nbt");
    }

    private Path getOversizedFile(int x, int z) {
        return this.path.getParent().resolve(this.path.getFileName().toString().replaceAll("\\.mca$", "") + "_oversized_" + x + "_" + z + ".nbt");
    }

    public synchronized net.minecraft.nbt.CompoundTag getOversizedData(int x, int z) throws IOException { // Lmili - Configurable region file format
        Path file = getOversizedFile(x, z);
        try (DataInputStream out = new DataInputStream(new java.io.BufferedInputStream(new java.util.zip.InflaterInputStream(Files.newInputStream(file))))) {
            return net.minecraft.nbt.NbtIo.read((java.io.DataInput) out);
        }

    }
    // Paper end
}
