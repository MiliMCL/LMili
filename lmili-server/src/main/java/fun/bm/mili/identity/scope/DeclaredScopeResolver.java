package fun.bm.mili.identity.scope;

import fun.bm.mili.lmili.api.identity.LmiliJsonLoader;
import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Mili start - fix：按 lmili.json 的 {@code mainClass} 声明计算「加载期检查闭包」。
 *
 * <p>背景（契约文档「主类声明与按范围检查」）：一份插件要能同时面向 paper / bukkit /
 * LMili，jar 里会包含只适配其中一个平台的类。加载时不应该把这些类全部链接一遍，否则
 * 在未提供的平台类上直接失败。因此：</p>
 * <ul>
 *   <li>{@code mainClass} 声明了一个或若干个根类时，只递归检查从这些根类出发、
 *       且<b>属于本插件 jar</b> 的类（签名引用 + 内部类）；外部平台类被跳过。</li>
 *   <li>{@code mainClass} 为字面量 {@code all} 时，检查插件 jar 内的<b>全部</b>类。</li>
 *   <li>未声明时回退到 {@code plugin.yml} 的 {@code main-class}。</li>
 * </ul>
 *
 * <p>校验只做「链接/解析」级别的 {@code Class.forName(name, false, loader)}，
 * 不执行任何静态初始化器，避免在加载期产生副作用。任一环节出现
 * {@link ClassNotFoundException} / {@link LinkageError} 都会以可读的
 * {@link InvalidPluginMetadataException} 拒绝该插件。</p>
 */
public final class DeclaredScopeResolver {

    /** 单次解析的访问上限，防止病态 jar 让启动卡死。 */
    private static final int MAX_VISITED = 20_000;

    private DeclaredScopeResolver() {}

    /**
     * 解析结果。
     *
     * @param checkAll      是否全量语义
     * @param ownedClasses  本插件 jar/目录内的全部类名
     * @param allowedClasses 允许发起调用的类闭包；{@code checkAll} 时为 {@code null}
     *                       （语义为「ownedClasses 全部允许」）
     */
    public record Scope(boolean checkAll,
                        @NotNull Set<String> ownedClasses,
                        @Nullable Set<String> allowedClasses) {
    }

    /**
     * 计算并校验声明的类作用域。
     *
     * @throws InvalidPluginMetadataException 声明的类不存在 / 链接失败 / 超出访问上限
     */
    @NotNull
    public static Scope resolve(@NotNull final Plugin plugin,
                                @Nullable final LmiliJsonLoader.Loaded loaded) {
        final String source = "lmili.json";
        // Mili start - fix: 允许 lmili.json 缺失（或解析失败被 lenient 路径吞掉）——
        // 此时没有可执法的声明范围，返回"未声明"语义而不是 NPE 中断启用流程。
        if (loaded == null) {
            final Set<String> ownedOrNull = enumerateOwnedClasses(plugin);
            return new Scope(false, ownedOrNull == null ? Set.of() : ownedOrNull, null);
        }
        // Mili end
        final ClassLoader loader = plugin.getClass().getClassLoader();
        if (loader == null) {
            throw new InvalidPluginMetadataException(source, "plugin class loader unavailable");
        }

        final Set<String> owned = enumerateOwnedClasses(plugin);
        final boolean declared = !loaded.mainClasses().isEmpty();
        final List<String> roots = rootsOf(plugin, loaded);

        // Mili start - fix: 枚举失败（或枚举结果为空——插件主类必然在 jar 内，
        // 空集只可能是枚举出了问题）时 fail-open 并警告。改造前枚举失败返回空集，
        // 随后「主类不在 owned 中」把未声明 mainClass 的既有插件误杀禁用。
        // 枚举是服务端侧的 IO 动作，它的失败不该归咎于插件；代价是本次不做
        // 作用域限制（allowed=null），运行期归属索引同样为空、按既有策略放行。
        if (owned == null || owned.isEmpty()) {
            java.util.logging.Logger.getLogger(DeclaredScopeResolver.class.getName())
                    .warning("[LMili] could not enumerate classes of plugin "
                            + plugin.getName() + "; skipping declared-scope enforcement "
                            + "for this plugin (fail-open)");
            return new Scope(loaded.checkAll(), Set.of(), null);
        }
        // Mili end

        if (loaded.checkAll()) {
            // 全量语义：逐个链接 jar 内全部类（initialize=false，无副作用）。
            for (final String name : owned) {
                link(name, loader, source);
            }
            return new Scope(true, owned, null);
        }

        // 未显式声明 mainClass（仅 plugin.yml 回退）：只校验根类可链接，
        // 不设运行期限制 —— 「未检查类」的执法对象是显式声明范围的插件。
        if (!declared) {
            for (final String root : roots) {
                if (!owned.contains(root)) {
                    throw new InvalidPluginMetadataException(source,
                            "main class '" + root + "' from plugin.yml was not found in plugin "
                                    + plugin.getName());
                }
                link(root, loader, source);
            }
            return new Scope(false, owned, null);
        }

        if (roots.isEmpty()) {
            // 既没有 mainClass 也没有 plugin.yml main-class：无法确定检查范围，
            // 保守起见不做闭包限制（allowed = 全部 owned），但不视为错误。
            return new Scope(false, owned, null);
        }

        final Set<String> allowed = new HashSet<>();
        final Deque<String> queue = new ArrayDeque<>(roots);
        int visited = 0;
        while (!queue.isEmpty()) {
            if (++visited > MAX_VISITED) {
                throw new InvalidPluginMetadataException(source,
                        "declared main-class closure exceeded " + MAX_VISITED
                                + " classes; refusing to guess the checked scope of "
                                + plugin.getName());
            }
            final String name = queue.poll();
            if (!allowed.add(name)) {
                continue;
            }
            if (!owned.contains(name)) {
                throw new InvalidPluginMetadataException(source,
                        "declared main class '" + name + "' was not found in plugin "
                                + plugin.getName());
            }
            link(name, loader, source);
            for (final String ref : referencesOf(name, loader, source)) {
                if (owned.contains(ref) && !allowed.contains(ref)) {
                    queue.add(ref);
                }
            }
        }
        return new Scope(false, owned, Collections.unmodifiableSet(allowed));
    }

    /** 声明的根类集合：lmili.json 优先，其次 plugin.yml 的 main-class。 */
    @NotNull
    private static List<String> rootsOf(@NotNull final Plugin plugin,
                                        @NotNull final LmiliJsonLoader.Loaded loaded) {
        final List<String> roots = new ArrayList<>();
        for (final String declared : loaded.mainClasses()) {
            final String trimmed = declared == null ? "" : declared.trim();
            if (!trimmed.isEmpty()) roots.add(trimmed.replace('/', '.'));
        }
        if (roots.isEmpty() && plugin instanceof JavaPlugin javaPlugin) {
            try {
                final String main = javaPlugin.getDescription().getMain();
                if (main != null && !main.isBlank()) {
                    roots.add(main.trim().replace('/', '.'));
                }
            } catch (final Throwable ignored) {
                // plugin.yml 不可读时保持空
            }
        }
        return roots;
    }

    private static void link(@NotNull final String name,
                             @NotNull final ClassLoader loader,
                             @NotNull final String source) {
        try {
            Class.forName(name, false, loader);
        } catch (final ClassNotFoundException e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' declared by the plugin could not be found", e);
        } catch (final LinkageError e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' failed linkage: " + e, e);
        }
    }

    /**
     * 反射展开一个类的「同插件引用」：父类、接口、字段类型、方法/构造器签名里的
     * 参数/返回/异常类型，以及内部类。泛型实参也会被展开（例如 {@code List<Foo>}）。
     */
    @NotNull
    private static Set<String> referencesOf(@NotNull final String name,
                                            @NotNull final ClassLoader loader,
                                            @NotNull final String source) {
        final Set<String> refs = new HashSet<>();
        final Class<?> type;
        try {
            type = Class.forName(name, false, loader);
        } catch (final ClassNotFoundException e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' disappeared during scope resolution", e);
        } catch (final LinkageError e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' failed linkage during scope resolution: " + e, e);
        }

        // Mili start - fix: 反射展开的 LinkageError 不得逃逸。改造前只有
        // Class.forName 被包装，getSuperclass/getDeclaredFields 等抛出的
        // LinkageError（父类/字段类型缺失）直接穿透 resolve() 与启用流程：
        // 插件保持启用（fail-open）且 seen 标记残留。类型级引用（父类/接口）
        // 链接失败是声明类本身不可用，按既有失败语义抛
        // InvalidPluginMetadataException 由 bootstrap 禁用；成员级反射
        // （字段/方法/构造器/内部类）失败只降级丢弃该成员的引用，
        // 不丢弃整类已收集的引用。
        try {
            addType(refs, type.getSuperclass());
            for (final Class<?> itf : type.getInterfaces()) addType(refs, itf);
        } catch (final LinkageError e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' failed linkage of its supertypes: " + e, e);
        }
        try {
            for (final Class<?> nested : type.getDeclaredClasses()) addType(refs, nested);
        } catch (final LinkageError | RuntimeException ignored) {
            // 成员级降级：内部类枚举失败不影响其余引用
        }
        try {
            for (final Field field : type.getDeclaredFields()) {
                try {
                    addGenericType(refs, field.getGenericType());
                } catch (final LinkageError | RuntimeException ignored) {
                    // 单个字段类型不可解析只丢该字段
                }
            }
        } catch (final LinkageError | RuntimeException ignored) {
            // 字段表整体不可读时退化为其余引用来源
        }
        try {
            for (final Method method : type.getDeclaredMethods()) {
                try {
                    addGenericType(refs, method.getGenericReturnType());
                    for (final Type p : method.getGenericParameterTypes()) addGenericType(refs, p);
                    for (final Type e : method.getGenericExceptionTypes()) addGenericType(refs, e);
                } catch (final LinkageError | RuntimeException ignored) {
                    // 单个方法签名不可解析只丢该方法
                }
            }
        } catch (final LinkageError | RuntimeException ignored) {
        }
        try {
            for (final Constructor<?> ctor : type.getDeclaredConstructors()) {
                try {
                    for (final Type p : ctor.getGenericParameterTypes()) addGenericType(refs, p);
                    for (final Type e : ctor.getGenericExceptionTypes()) addGenericType(refs, e);
                } catch (final LinkageError | RuntimeException ignored) {
                    // 单个构造器签名不可解析只丢该构造器
                }
            }
        } catch (final LinkageError | RuntimeException ignored) {
        }
        // Mili end
        // Mili start - fix(review): 补上「只出现在方法体内」的同插件类
        // （如 {@code new Helper()}、catch/局部变量类型）—— 反射签名看不到它们，
        // 运行期从这些类发起的提交会被误判越界并在累计后触发自动降级。
        refs.addAll(bytecodeReferencesOf(name, loader));
        // Mili end
        return refs;
    }

    /**
     * Mili start - fix(review): 解析 class 文件常量池中的类型引用（ASM）。
     * 读取失败（非 classpath 资源/字节码不可得）时返回空集，退化为仅反射结果。
     */
    private static Set<String> bytecodeReferencesOf(@NotNull final String name,
                                                   @NotNull final ClassLoader loader) {
        final String resource = name.replace('.', '/') + ".class";
        try (java.io.InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return Set.of();
            }
            final org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(in);
            final Set<String> refs = new HashSet<>();
            try {
            reader.accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override
                public void visit(final int version, final int access, final String visitedName,
                                  final String signature, final String superName,
                                  final String[] interfaces) {
                    addInternalName(refs, superName);
                    if (interfaces != null) {
                        for (final String itf : interfaces) addInternalName(refs, itf);
                    }
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(final int access, final String fieldName,
                                                                 final String descriptor, final String signature,
                                                                 final Object value) {
                    // Mili start - fix: 字段描述符是类型描述符（如 Ljava/lang/String;），
                    // 不能喂给只接受方法描述符的 getArgumentTypes——改造前任何带对象
                    // 字段的类都会在此抛异常，被外层 catch 吞掉后整类字节码引用全丢。
                    addFieldDescriptor(refs, descriptor);
                    // Mili end
                    return null;
                }

                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(final int access, final String methodName,
                                                                   final String descriptor, final String signature,
                                                                   final String[] exceptions) {
                    addMethodDescriptor(refs, descriptor);
                    if (exceptions != null) {
                        for (final String ex : exceptions) addInternalName(refs, ex);
                    }
                    return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public void visitTypeInsn(final int opcode, final String insnType) {
                            addInternalName(refs, insnType);
                        }

                        @Override
                        public void visitMethodInsn(final int opcode, final String owner, final String mName,
                                                    final String mDesc, final boolean isInterface) {
                            addInternalName(refs, owner);
                            addMethodDescriptor(refs, mDesc);
                        }

                        @Override
                        public void visitFieldInsn(final int opcode, final String owner, final String fName,
                                                   final String fDesc) {
                            addInternalName(refs, owner);
                            addFieldDescriptor(refs, fDesc);
                        }

                        @Override
                        public void visitLdcInsn(final Object value) {
                            if (value instanceof org.objectweb.asm.Type type) {
                                addTypeObject(refs, type);
                            }
                        }

                        @Override
                        public void visitMultiANewArrayInsn(final String arrayDesc, final int numDimensions) {
                            addFieldDescriptor(refs, arrayDesc);
                        }
                    };
                }
            }, org.objectweb.asm.ClassReader.SKIP_FRAMES | org.objectweb.asm.ClassReader.SKIP_DEBUG);
            } catch (final RuntimeException e) {
                // Mili start - fix: 解析中途失败保留已收集的引用，不整类丢弃
                return refs;
                // Mili end
            }
            return refs;
        } catch (final java.io.IOException | RuntimeException e) {
            return Set.of();
        }
    }

    private static void addInternalName(@NotNull final Set<String> out, @Nullable final String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return;
        }
        if (internalName.charAt(0) == '[') {
            addFieldDescriptor(out, internalName);
            return;
        }
        out.add(internalName.replace('/', '.'));
    }

    /**
     * Mili start - fix: 字段/数组类型描述符用 {@code Type.getType} 解析；
     * 方法描述符才用 getArgumentTypes/getReturnType。两者都按成员粒度降级：
     * 单个畸形描述符只丢该成员，绝不让异常穿透 visitor 把整类引用丢弃
     * （改造前外层 catch 返回空集，闭包随之缺类、运行期误判越界）。
     */
    private static void addFieldDescriptor(@NotNull final Set<String> out,
                                           @Nullable final String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return;
        }
        try {
            addTypeObject(out, org.objectweb.asm.Type.getType(descriptor));
        } catch (final RuntimeException ignored) {
            // 单个字段描述符畸形只丢该字段
        }
    }

    private static void addMethodDescriptor(@NotNull final Set<String> out,
                                            @Nullable final String descriptor) {
        if (descriptor == null || descriptor.isEmpty()) {
            return;
        }
        try {
            for (final org.objectweb.asm.Type type : org.objectweb.asm.Type.getArgumentTypes(descriptor)) {
                addTypeObject(out, type);
            }
            addTypeObject(out, org.objectweb.asm.Type.getReturnType(descriptor));
        } catch (final RuntimeException ignored) {
            // 单个方法描述符畸形只丢该方法
        }
    }
    // Mili end

    private static void addTypeObject(@NotNull final Set<String> out, @NotNull final org.objectweb.asm.Type type) {
        if (type.getSort() == org.objectweb.asm.Type.OBJECT) {
            out.add(type.getClassName());
        } else if (type.getSort() == org.objectweb.asm.Type.ARRAY) {
            final org.objectweb.asm.Type elem = type.getElementType();
            if (elem.getSort() == org.objectweb.asm.Type.OBJECT) {
                out.add(elem.getClassName());
            }
        }
    }

    private static void addGenericType(@NotNull final Set<String> out, @Nullable final Type type) {
        if (type instanceof Class<?> clazz) {
            addType(out, clazz);
        } else if (type instanceof ParameterizedType parameterized) {
            addGenericType(out, parameterized.getRawType());
            for (final Type arg : parameterized.getActualTypeArguments()) {
                addGenericType(out, arg);
            }
        }
    }

    private static void addType(@NotNull final Set<String> out, @Nullable final Class<?> type) {
        if (type == null) return;
        Class<?> cursor = type;
        while (cursor.isArray()) cursor = cursor.getComponentType();
        final String name = cursor.getName();
        if (cursor.isPrimitive() || name.startsWith("java.") || name.startsWith("javax.")) {
            return;
        }
        out.add(name);
    }

    /**
     * 枚举插件自身的全部类名。代码来源是 jar 时遍历条目；是目录时递归 walk。
     *
     * <p>Mili start - fix: 枚举失败返回 {@code null}（与「成功枚举但为空」区分），
     * 调用方据此 fail-open；改造前失败与空集同义，导致主类缺失误判禁用。</p>
     */
    @Nullable
    private static Set<String> enumerateOwnedClasses(@NotNull final Plugin plugin) {
        final Set<String> out = new HashSet<>();
        try {
            final CodeSource codeSource = plugin.getClass().getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            final URI uri = codeSource.getLocation().toURI();
            final Path path = Path.of(uri);
            if (Files.isRegularFile(path)) {
                final String fileName = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (!fileName.endsWith(".jar") && !fileName.endsWith(".zip")) {
                    return null;
                }
                try (JarFile jar = new JarFile(path.toFile())) {
                    final var entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        final JarEntry entry = entries.nextElement();
                        final String entryName = entry.getName();
                        if (entryName.endsWith(".class")) {
                            // Mili start - fix: 模块/包描述符不是可链接的类，且多版本 JAR
                            // （如 spark-lmili 带 META-INF/versions/9/module-info.class）会
                            // 让 Class.forName 抛 ACC_MODULE 的 LinkageError，必须排除。
                            // 多版本条目（META-INF/versions/<n>/...）是同名类的另一实现，
                            // 拼出的 "META-INF.versions.9.com.foo.Bar" 是伪类名，
                            // mainClass:"all" 时逐个 link 必失败——整棵 META-INF 下的
                            // .class 都不是可按名加载的插件类，一律跳过。
                            if (entryName.startsWith("META-INF/")) {
                                continue;
                            }
                            final String binaryName = entryName.substring(0, entryName.length() - ".class".length());
                            if (!binaryName.endsWith("module-info") && !binaryName.endsWith("package-info")) {
                                out.add(binaryName.replace('/', '.'));
                            }
                            // Mili end
                        }
                    }
                }
            } else if (Files.isDirectory(path)) {
                try (var stream = Files.walk(path)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".class"))
                            .forEach(p -> {
                                final String relative = path.relativize(p).toString();
                                // Mili start - fix: 同 jar 分支，跳过 META-INF 下的伪类名
                                if (relative.replace(File.separatorChar, '/').startsWith("META-INF/")) {
                                    return;
                                }
                                // Mili end
                                final String binaryName = relative.substring(0, relative.length() - ".class".length());
                                // Mili start - fix: 同 jar 分支，排除 module/package 描述符
                                if (binaryName.endsWith("module-info") || binaryName.endsWith("package-info")) {
                                    return;
                                }
                                // Mili end
                                out.add(binaryName.replace(File.separatorChar, '.'));
                            });
                }
            } else {
                return null;
            }
        } catch (final Throwable t) {
            // Mili start - fix: 枚举失败返回 null，由调用方 fail-open 并警告
            java.util.logging.Logger.getLogger(DeclaredScopeResolver.class.getName())
                    .warning("[LMili] failed to enumerate classes of plugin "
                            + plugin.getName() + ": " + t);
            return null;
            // Mili end
        }
        return out;
    }

    /** 供诊断使用：把作用域规模暴露给 {@code /pluginid info}。 */
    @NotNull
    public static Map<String, Object> describe(@NotNull final Scope scope) {
        final Map<String, Object> map = new HashMap<>();
        map.put("checkAll", scope.checkAll());
        map.put("ownedClasses", scope.ownedClasses().size());
        map.put("allowedClasses", scope.allowedClasses() == null
                ? -1 : scope.allowedClasses().size());
        return map;
    }
}
