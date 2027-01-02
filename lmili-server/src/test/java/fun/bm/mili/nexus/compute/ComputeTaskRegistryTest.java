package fun.bm.mili.nexus.compute;

import com.github.luben.zstd.Zstd;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 白名单计算任务注册表与内置任务的真实输出测试。
 */
class ComputeTaskRegistryTest {

    @Test
    void exposesOnlyBuiltinWhitelist() {
        final ComputeTaskRegistry registry = ComputeTaskRegistry.withBuiltins();
        assertEquals(3, registry.size());
        assertNotNull(registry.find("nexus.compute.sha256-hex").orElse(null));
        assertNotNull(registry.find("nexus.compute.fnv1a-64-hex").orElse(null));
        assertNotNull(registry.find("nexus.compute.zstd-compress").orElse(null));
        assertTrue(registry.find("nexus.compute.evil").isEmpty());
        assertTrue(registry.all().stream().noneMatch(task -> task.id().startsWith("nexus.compute.evil")));
    }

    @Test
    void sha256MatchesKnownVector() throws Exception {
        final ComputeTask task = ComputeTaskRegistry.withBuiltins()
                .find("nexus.compute.sha256-hex").orElseThrow();
        assertEquals(1, task.implVersion());
        assertEquals(ComputeTask.Visibility.GLOBAL, task.visibility());

        final byte[] out = task.execute("abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                new String(out, StandardCharsets.US_ASCII));
    }

    @Test
    void fnv1aMatchesKnownVectors() throws Exception {
        final ComputeTask task = ComputeTaskRegistry.withBuiltins()
                .find("nexus.compute.fnv1a-64-hex").orElseThrow();

        // FNV-1a 64 标准参考向量
        assertEquals("cbf29ce484222325", new String(task.execute(new byte[0]),
                StandardCharsets.US_ASCII));
        assertEquals("af63dc4c8601ec8c", new String(task.execute(
                "a".getBytes(StandardCharsets.UTF_8)), StandardCharsets.US_ASCII));
        assertEquals("e71fa2190541574b", new String(task.execute(
                "abc".getBytes(StandardCharsets.UTF_8)), StandardCharsets.US_ASCII));
    }

    @Test
    void zstdCompressionRoundTripsRealPayload() throws Exception {
        final ComputeTask task = ComputeTaskRegistry.withBuiltins()
                .find("nexus.compute.zstd-compress").orElseThrow();
        assertEquals(64 * 1024, task.maxInputBytes());

        final byte[] input = "nexus-compress-测试".repeat(200).getBytes(StandardCharsets.UTF_8);
        final byte[] compressed = task.execute(input);
        assertTrue(compressed.length > 0);
        assertFalse(java.util.Arrays.equals(input, compressed));

        final long originalSize = Zstd.decompressedSize(compressed);
        assertEquals(input.length, (int) originalSize);
        assertArrayEquals(input, Zstd.decompress(compressed, (int) originalSize));
    }

    @Test
    void defaultMaxInputBytesIs64KiB() {
        final ComputeTask sha = ComputeTaskRegistry.withBuiltins()
                .find("nexus.compute.sha256-hex").orElseThrow();
        assertEquals(64 * 1024, sha.maxInputBytes());
    }
}
