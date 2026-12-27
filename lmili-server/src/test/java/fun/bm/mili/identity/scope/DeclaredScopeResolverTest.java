package fun.bm.mili.identity.scope;

import fun.bm.mili.lmili.api.identity.LmiliJsonLoader;
import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主类声明作用域解析回归测试。
 *
 * <p>用临时目录 + 子类加载器构造一个「只有夹具类的插件 jar」，从而守护契约中的三条语义：</p>
 * <ul>
 *   <li>{@code mainClass: "all"} 链接本插件全部类；</li>
 *   <li>显式主类只展开同插件的引用闭包，外部平台类不算入允许集合；</li>
 *   <li>声明的根类缺失时以可读错误拒绝，而不是静默放行。</li>
 * </ul>
 */
class DeclaredScopeResolverTest {

    private static final String BASE = "{\n"
            + "  \"id\": \"xucy.scope\",\n"
            + "  \"name\": \"Scope\",\n"
            + "  \"version\": \"1.0.0\",\n"
            + "  \"publisher\": \"xucy\",\n"
            + "  \"schedulerDelegation\": \"LMILI_REQUIRED\"\n"
            + "}";

    private Path fixtureDir;
    private URLClassLoader loader;
    private Plugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        this.fixtureDir = Files.createTempDirectory("lmili-scope-");
        copyFixture("DeclaredScopeResolverTest$FixturePlugin.class");
        copyFixture("DeclaredScopeResolverTest$Root.class");
        copyFixture("DeclaredScopeResolverTest$Deeper.class");
        copyFixture("DeclaredScopeResolverTest$Unrelated.class");
        copyFixture("DeclaredScopeResolverTest$BodyRoot.class");
        copyFixture("DeclaredScopeResolverTest$BodyHelper.class");

        this.loader = isolatedLoader(new URL[]{this.fixtureDir.toUri().toURL()});
        final Class<?> clazz = Class.forName(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$FixturePlugin",
                true, this.loader);
        this.plugin = (Plugin) clazz.getDeclaredConstructor().newInstance();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (this.loader != null) {
            this.loader.close();
        }
        if (this.fixtureDir != null) {
            try (var walk = Files.walk(this.fixtureDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final Exception ignored) {
                        // 临时目录清理失败不影响断言结果
                    }
                });
            }
        }
    }

    @Test
    void checkAllLinksEveryOwnedClass() {
        final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                + ",\n  \"mainClass\": \"all\"\n}");

        final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(this.plugin, loaded);

        assertTrue(scope.checkAll(), "mainClass=all 必须是全量语义");
        assertNull(scope.allowedClasses(), "全量语义下允许集合为 null（= owned 全部）");
        assertTrue(scope.ownedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Root"));
        assertTrue(scope.ownedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Unrelated"));
        assertTrue(scope.ownedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$FixturePlugin"));
    }

    @Test
    void explicitMainClassExpandsOnlySamePluginClosure() {
        final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                + ",\n  \"mainClass\": \"fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Root\"\n}");

        final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(this.plugin, loaded);

        assertFalse(scope.checkAll(), "单个主类不是全量语义");
        assertNotNull(scope.allowedClasses(), "显式声明必须给出运行期可执法的作用域");
        assertTrue(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Root"));
        assertTrue(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Deeper"),
                "闭包必须沿同插件引用递归展开");
        assertFalse(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Unrelated"),
                "未被声明闭包引用的同类不得进入允许集合");
        assertFalse(scope.allowedClasses().contains("org.bukkit.plugin.Plugin"),
                "外部平台类不是本插件拥有的类，绝不进入作用域");
    }

    @Test
    void multipleRootsUnionTheirClosures() {
        final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                + ",\n  \"mainClass\": [\n"
                + "    \"fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Root\",\n"
                + "    \"fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Unrelated\"\n"
                + "  ]\n}");

        final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(this.plugin, loaded);

        assertTrue(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Deeper"));
        assertTrue(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Unrelated"));
    }

    @Test
    void enumeratesOwnedClassesFromJar() throws Exception {
        final Path jar = Files.createTempFile("lmili-scope-", ".jar");
        final URLClassLoader jarLoader = isolatedLoader(new URL[]{jar.toUri().toURL()});
        try {
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
                for (final String fixture : List.of(
                        "DeclaredScopeResolverTest$FixturePlugin.class",
                        "DeclaredScopeResolverTest$Root.class",
                        "DeclaredScopeResolverTest$Deeper.class",
                        "DeclaredScopeResolverTest$Unrelated.class")) {
                    out.putNextEntry(new JarEntry("fun/bm/mili/identity/scope/" + fixture));
                    try (InputStream in = getClass().getClassLoader().getResourceAsStream(
                            "fun/bm/mili/identity/scope/" + fixture)) {
                        assertNotNull(in, "缺少夹具资源: " + fixture);
                        in.transferTo(out);
                    }
                    out.closeEntry();
                }
            }
            final Class<?> clazz = Class.forName(
                    "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$FixturePlugin",
                    true, jarLoader);
            final Plugin jarPlugin = (Plugin) clazz.getDeclaredConstructor().newInstance();
            final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                    + ",\n  \"mainClass\": \"all\"\n}");

            final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(jarPlugin, loaded);

            assertTrue(scope.checkAll());
            assertTrue(scope.ownedClasses().contains(
                    "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Root"));
            assertTrue(scope.ownedClasses().contains(
                    "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Unrelated"));
            assertFalse(scope.ownedClasses().contains(
                    "fun.bm.mili.identity.scope.DeclaredScopeResolverTest"),
                    "宿主测试类不在插件 jar 内，不得被计入本插件拥有类");
        } finally {
            jarLoader.close();
            Files.deleteIfExists(jar);
        }
    }

    @Test
    void missingDeclaredRootIsRejected() {
        final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                + ",\n  \"mainClass\": \"fun.bm.mili.identity.scope.DeclaredScopeResolverTest$Missing\"\n}");

        assertThrows(InvalidPluginMetadataException.class,
                () -> DeclaredScopeResolver.resolve(this.plugin, loaded),
                "声明了不存在的根类必须在加载期拒绝");
    }

    @Test
    void undeclaredFallsBackWithoutRestrictingScope() {
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(BASE);

        final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(this.plugin, loaded);

        assertFalse(scope.checkAll());
        assertNull(scope.allowedClasses(),
                "未显式声明时不做运行期作用域限制（回退路径由 plugin.yml 决定入口）");
        assertFalse(scope.ownedClasses().isEmpty());
    }

    /**
     * 构造「夹具类优先走本地 URL、其余委托宿主」的子加载器。
     *
     * <p>必须屏蔽宿主测试类：否则 {@code Class.forName} 会优先从父加载器命中
     * 测试类本身，{@code enumerateOwnedClasses} 就会把整个测试目录当作插件内容，
     * 目录分支与 jar 分支的枚举语义都将失去验证意义。</p>
     */
    @Test
    void closureIncludesMethodBodyOnlyReferencesDespiteObjectFields() {
        final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                + ",\n  \"mainClass\": \"fun.bm.mili.identity.scope.DeclaredScopeResolverTest$BodyRoot\"\n}");

        final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(this.plugin, loaded);

        assertTrue(scope.allowedClasses().contains(
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$BodyHelper"),
                "只出现在方法体内的同插件类必须进入闭包（字段描述符解析不得丢弃整类引用）");
    }

    @Test
    void checkAllSkipsMultiReleaseJarEntries() throws Exception {
        final Path jar = Files.createTempFile("lmili-scope-mr-", ".jar");
        final URLClassLoader jarLoader = isolatedLoader(new URL[]{jar.toUri().toURL()});
        try {
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
                for (final String fixture : List.of(
                        "DeclaredScopeResolverTest$FixturePlugin.class",
                        "DeclaredScopeResolverTest$Root.class",
                        "DeclaredScopeResolverTest$Deeper.class")) {
                    out.putNextEntry(new JarEntry("fun/bm/mili/identity/scope/" + fixture));
                    try (InputStream in = getClass().getClassLoader().getResourceAsStream(
                            "fun/bm/mili/identity/scope/" + fixture)) {
                        assertNotNull(in);
                        in.transferTo(out);
                    }
                    out.closeEntry();
                }
                // 多版本条目：伪类名 META-INF.versions.9... 不得被当作插件类 link
                out.putNextEntry(new JarEntry(
                        "META-INF/versions/9/fun/bm/mili/identity/scope/DeclaredScopeResolverTest$Root.class"));
                out.write(new byte[]{0x00, 0x01, 0x02});
                out.closeEntry();
                out.putNextEntry(new JarEntry("META-INF/versions/9/module-info.class"));
                out.write(new byte[]{0x00, 0x01, 0x02});
                out.closeEntry();
            }
            final Class<?> clazz = Class.forName(
                    "fun.bm.mili.identity.scope.DeclaredScopeResolverTest$FixturePlugin",
                    true, jarLoader);
            final Plugin jarPlugin = (Plugin) clazz.getDeclaredConstructor().newInstance();
            final LmiliJsonLoader.Loaded loaded = parse(BASE.substring(0, BASE.length() - 2)
                    + ",\n  \"mainClass\": \"all\"\n}");

            final DeclaredScopeResolver.Scope scope = DeclaredScopeResolver.resolve(jarPlugin, loaded);

            assertTrue(scope.checkAll());
            assertTrue(scope.ownedClasses().stream().noneMatch(n -> n.startsWith("META-INF")),
                    "多版本 jar 条目不得进入 owned 集合");
        } finally {
            jarLoader.close();
            Files.deleteIfExists(jar);
        }
    }

    private URLClassLoader isolatedLoader(final URL[] urls) {
        return new URLClassLoader(urls, new FixtureHidingParent(getClass().getClassLoader()));
    }

    /** 对夹具包名（含外部测试类）抛出 ClassNotFoundException，强制子加载器自行加载。 */
    private static final class FixtureHidingParent extends ClassLoader {

        private static final String PREFIX =
                "fun.bm.mili.identity.scope.DeclaredScopeResolverTest";

        private final ClassLoader delegate;

        FixtureHidingParent(final ClassLoader delegate) {
            super(null);
            this.delegate = delegate;
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve)
                throws ClassNotFoundException {
            if (name.startsWith(PREFIX)) {
                throw new ClassNotFoundException(name);
            }
            return this.delegate.loadClass(name);
        }
    }

    private static LmiliJsonLoader.Loaded parse(final String json) {
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertNotNull(loaded, "测试夹具 JSON 必须可解析");
        return loaded;
    }

    private void copyFixture(final String fileName) throws Exception {
        final String resource = "fun/bm/mili/identity/scope/" + fileName;
        final URL url = getClass().getClassLoader().getResource(resource);
        assertNotNull(url, "缺少夹具类资源: " + resource);
        final Path target = this.fixtureDir.resolve(resource);
        Files.createDirectories(target.getParent());
        try (InputStream in = url.openStream()) {
            Files.copy(in, target);
        }
    }

    // ------------------------------------------------------------------
    // 夹具类型：只包含在临时目录中，模拟一个极小的插件 jar。
    // ------------------------------------------------------------------

    /** 模拟插件入口：实现 Plugin 以便解析器读取其类加载器与代码来源。 */
    public static class FixturePlugin implements Plugin {
        @Override public File getDataFolder() { return null; }
        @Override public PluginDescriptionFile getDescription() { return null; }
        @Override public io.papermc.paper.plugin.configuration.PluginMeta getPluginMeta() { return null; }
        @Override public org.bukkit.configuration.file.FileConfiguration getConfig() { return null; }
        @Override public InputStream getResource(final String name) { return null; }
        @Override public void saveConfig() { }
        @Override public void saveDefaultConfig() { }
        @Override public void saveResource(final String name, final boolean replace) { }
        @Override public void reloadConfig() { }
        @Override public PluginLoader getPluginLoader() { return null; }
        @Override public org.bukkit.Server getServer() { return null; }
        @Override public boolean isEnabled() { return true; }
        @Override public void onDisable() { }
        @Override public void onLoad() { }
        @Override public void onEnable() { }
        @Override public boolean isNaggable() { return false; }
        @Override public void setNaggable(final boolean naggable) { }
        @Override public ChunkGenerator getDefaultWorldGenerator(final String worldName, final String id) { return null; }
        @Override public BiomeProvider getDefaultBiomeProvider(final String worldName, final String id) { return null; }
        @Override public Logger getLogger() { return null; }
        @Override public String getName() { return "fixture"; }
        @Override public String namespace() { return "fixture"; }
        @Override public io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager<Plugin> getLifecycleManager() { return null; }
        @Override public boolean onCommand(final CommandSender sender, final Command command,
                                          final String label, final String[] args) { return false; }
        @Override public List<String> onTabComplete(final CommandSender sender, final Command command,
                                                   final String label, final String[] args) { return List.of(); }
    }

    /** 声明的根类：字段/方法签名引用 {@link Deeper} 与外部平台类型。 */
    public static class Root {
        Deeper deeper;
        org.bukkit.plugin.Plugin external;
        Deeper touch() { return this.deeper; }
    }

    /** 闭包中的第二层：只被 Root 引用。 */
    public static class Deeper {
    }

    /** 同 jar 内但不在声明闭包中。 */
    public static class Unrelated {
    }

    /**
     * 字段是对象类型（触发字段描述符解析）且只在方法体内引用 BodyHelper
     * （签名里看不到）。改造前字段描述符被喂给方法描述符 API 抛异常，
     * 整类字节码引用被吞，BodyHelper 进不了闭包。
     */
    public static class BodyRoot {
        String label;

        Object make() {
            return new BodyHelper();
        }
    }

    /** 只被 BodyRoot 方法体引用的同插件类。 */
    public static class BodyHelper {
    }
}
