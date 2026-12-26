package fun.bm.mili.lmili.bootstrap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BundledPluginInstaller} 的 spark 配置默认值测试。
 *
 * <p>守护两件事：①平台判定只放行带原生采样库的 Linux/macOS；
 * ②无原生库平台首次安装写入 100ms 采样间隔，且<strong>绝不覆盖</strong>服主已有配置。</p>
 */
class BundledPluginInstallerTest {

    @Test
    void nativeSamplerSupportedPlatforms() {
        assertTrue(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Linux", "amd64"));
        assertTrue(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Linux", "aarch64"));
        assertTrue(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Linux", "x86_64"));
    }

    @Test
    void nativeSamplerUnsupportedPlatforms() {
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Windows 11", "amd64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Windows Server 2022", "x86_64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("FreeBSD", "amd64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Linux", "arm"));
        // 随包产物排除了 macos 原生库，macOS 同样回退 Java 采样引擎
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Mac OS X", "x86_64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Mac OS X", "aarch64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported(null, "amd64"));
        assertFalse(BundledPluginInstaller.isAsyncProfilerPlatformSupported("Linux", null));
    }

    @Test
    void writesFallbackIntervalWhenNoNativeSampler(@TempDir Path pluginsDir) throws Exception {
        BundledPluginInstaller.writeSparkSamplerDefaults(pluginsDir, false);

        final Path config = pluginsDir.resolve("spark").resolve("config.json");
        assertTrue(Files.isRegularFile(config), "spark config should be created");
        final String json = Files.readString(config);
        assertTrue(json.contains("\"backgroundProfiler\": true"), json);
        assertTrue(json.contains("\"backgroundProfilerInterval\": 100"), json);
    }

    @Test
    void keepsSparkDefaultIntervalOnNativePlatforms(@TempDir Path pluginsDir) throws Exception {
        BundledPluginInstaller.writeSparkSamplerDefaults(pluginsDir, true);

        final Path config = pluginsDir.resolve("spark").resolve("config.json");
        assertTrue(Files.isRegularFile(config), "spark config should be created");
        final String json = Files.readString(config);
        assertTrue(json.contains("\"backgroundProfiler\": true"), json);
        assertFalse(json.contains("backgroundProfilerInterval"), json);
    }

    @Test
    void neverOverwritesExistingServerOwnerConfig(@TempDir Path pluginsDir) throws Exception {
        final Path config = pluginsDir.resolve("spark").resolve("config.json");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "{ \"backgroundProfiler\": false }\n");

        BundledPluginInstaller.writeSparkSamplerDefaults(pluginsDir, false);

        assertEquals("{ \"backgroundProfiler\": false }\n", Files.readString(config));
    }
}
