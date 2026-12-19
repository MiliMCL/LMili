package fun.bm.mili.lmili.data;

import abomination.IRegionFile;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * Mili - MCA ({@code .mca}) region file bridge for 26.3.
 *
 * <p>26.3 上游 {@link RegionFile} 不再实现 {@link IRegionFile}：可配置区域文件格式所需的
 * minecraft 补丁在本版本服务端并未生效。该子类把接口补回来，使 {@code EnumRegionFormat.MCA}
 * 仍返回可用的区域文件，所有存储操作继续委托给原实现。
 *
 * <p>26.3 删除了 {@code RegionFile#isOversized}/{@code getOversizedData}；超大区块改为外部
 * {@code .mcc} 并由 {@code getChunkDataInputStream} 整体返回，因此 oversized 访问器保持
 * Linear 的默认语义（false / no-op / 不支持）。
 */
public final class McaRegionFile extends RegionFile implements IRegionFile {

    public McaRegionFile(final RegionStorageInfo info, final Path filePath, final Path folder, final boolean sync) throws IOException {
        super(info, filePath, folder, sync);
    }

    @Override
    public void write(final ChunkPos pos, final ByteBuffer buf) throws IOException {
        // RegionFile#write 为 protected，这里放宽为 public 以满足 IRegionFile
        super.write(pos, buf);
    }

    @Override
    public boolean recalculateHeader() throws IOException {
        return this.moonrise$recalculateHeader();
    }

    @Override
    public boolean isOversized(final int x, final int z) {
        return false;
    }

    @Override
    public void setOversized(final int x, final int z, final boolean oversized) {
        // no-op：26.3 在 RegionFile 内部处理超大区块
    }

    @Override
    public CompoundTag getOversizedData(final int x, final int z) throws IOException {
        throw new UnsupportedOperationException("26.3 RegionFile does not expose oversized chunk data");
    }
}
