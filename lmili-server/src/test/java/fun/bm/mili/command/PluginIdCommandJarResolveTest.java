package fun.bm.mili.command;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code /pluginid load|run|reload <name>} 的插件文件定位回归测试。
 *
 * <p>守护三条语义：<b>不补 {@code .jar} 后缀</b>（plugins 目录里的改名/定制文件
 * 按原样命中）、原样精确优先、大小写不敏感回退；找不到返回 null（交由命令走
 * i18n「文件不存在」分支）。</p>
 */
class PluginIdCommandJarResolveTest {

    @TempDir
    Path dir;

    private File touch(final String name) throws Exception {
        final Path path = this.dir.resolve(name);
        Files.createFile(path);
        return path.toFile();
    }

    @Test
    void resolvesRenamedFileWithoutAppendingJarExtension() throws Exception {
        final File custom = this.touch("MyPlugin");

        assertEquals(custom, PluginIdCommand.resolveJarIn(this.dir.toFile(), "MyPlugin"),
                "无后缀的定制文件必须原样命中，不得被忽略");
    }

    @Test
    void bareNameDoesNotFindJarOnlyFile() throws Exception {
        this.touch("MyPlugin.jar");

        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "MyPlugin"),
                "不允许自动补 .jar 后缀去命中别的文件");
    }

    @Test
    void acceptsExplicitJarExtension() throws Exception {
        final File jar = this.touch("MyPlugin.jar");

        assertEquals(jar, PluginIdCommand.resolveJarIn(this.dir.toFile(), "MyPlugin.jar"));
    }

    @Test
    void fallsBackCaseInsensitively() throws Exception {
        final File jar = this.touch("spark-lmili-1.0.jar");

        assertEquals(jar, PluginIdCommand.resolveJarIn(this.dir.toFile(), "SPARK-LMILI-1.0.JAR"),
                "用户输入与磁盘大小写不一致时必须回退匹配");
    }

    @Test
    void fallsBackCaseInsensitivelyForRenamedFiles() throws Exception {
        final File custom = this.touch("MyPlugin");

        assertEquals(custom, PluginIdCommand.resolveJarIn(this.dir.toFile(), "myplugin"),
                "无后缀定制文件同样支持大小写不敏感回退");
    }

    @Test
    void ignoresUnrelatedFiles() throws Exception {
        this.touch("notes.txt");
        this.touch("config.yml");

        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "notes"),
                "只匹配输入对应的原样文件名，不误命中无关文件");
    }

    @Test
    void rejectsPathTraversalInput() {
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "../evil"));
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "sub/plugin"));
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "."));
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), ".."));
    }

    @Test
    void missingJarReturnsNull() {
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "Absent"));
    }

    @Test
    void blankOrNullInputReturnsNull() throws Exception {
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), null));
        assertNull(PluginIdCommand.resolveJarIn(this.dir.toFile(), "  "));
        assertNull(PluginIdCommand.resolveJarIn(null, "anything"));
    }

    @Test
    void loadedLookupPrefersRawInputThenJarBaseName() {
        final PluginManager pm = mock(PluginManager.class);
        final Plugin byRaw = mock(Plugin.class);
        final Plugin byBase = mock(Plugin.class);
        when(pm.getPlugin("SPARK-LMILI")).thenReturn(byRaw);
        when(pm.getPlugin("spark-lmili")).thenReturn(byBase);
        final File jar = this.dir.resolve("spark-lmili.jar").toFile();

        assertEquals(byRaw, PluginIdCommand.findLoadedPlugin(pm, jar, "SPARK-LMILI"),
                "原样输入命中时必须优先于 jar 基名");
        assertEquals(byBase, PluginIdCommand.findLoadedPlugin(pm, jar, "other"),
                "输入未命中时应回退到 jar 基名（去 .jar）");
    }

    @Test
    void loadedLookupReturnsNullWhenNothingMatches() {
        final PluginManager pm = mock(PluginManager.class);
        assertNull(PluginIdCommand.findLoadedPlugin(pm, null, "absent"));
        assertNull(PluginIdCommand.findLoadedPlugin(
                pm, this.dir.resolve("nothing.jar").toFile(), "absent"));
    }

    @Test
    void baseNameOnlyStripsJarExtension() throws Exception {
        assertEquals("MyPlugin", PluginIdCommand.baseNameOf(this.touch("MyPlugin")),
                "无后缀定制文件名不得被截断");
        assertEquals("MyPlugin", PluginIdCommand.baseNameOf(this.touch("MyPlugin.jar")));
        assertEquals("MyPlugin.jar.disabled",
                PluginIdCommand.baseNameOf(this.touch("MyPlugin.jar.disabled")),
                "非 .jar 结尾的文件保持原样");
    }
}
