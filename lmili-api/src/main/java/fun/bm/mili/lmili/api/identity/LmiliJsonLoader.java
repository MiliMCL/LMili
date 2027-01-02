package fun.bm.mili.lmili.api.identity;

import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Loader for the {@code lmili.json} metadata file.
 *
 * <h2>Location</h2>
 * <p>The file lives at the <em>JAR root</em>, side by side with
 * {@code plugin.yml}:</p>
 * <pre>
 * my-plugin.jar
 * ├── plugin.yml
 * ├── lmili.json
 * └── fun/xucy/myplugin/...
 * </pre>
 *
 * <h2>Schema</h2>
 * <p>Required:</p>
 * <ul>
 *   <li>{@code id}          &mdash; canonical plugin id (see {@link PluginId})</li>
 *   <li>{@code name}        &mdash; human-readable plugin name</li>
 *   <li>{@code version}     &mdash; SemVer recommended</li>
 *   <li>{@code publisher}   &mdash; publisher id (this stage: metadata only)</li>
 * </ul>
 * <p>Optional:</p>
 * <ul>
 *   <li>{@code type}        &mdash; {@code "plugin"} (default) or {@code "addon"}</li>
 *   <li>{@code parent}      &mdash; required when {@code type == "addon"}; must equal id.parentId()</li>
 *   <li>{@code dependencies} &mdash; free-form list of addon ids this plugin needs</li>
 *   <li>{@code trust}       &mdash; declared trust level (still defaults to UNKNOWN at runtime)</li>
 *   <li>{@code resourcePack} &mdash; {@code true} asks LMili to run this plugin's resource-pack
 *        work on a dedicated per-plugin thread (see the server-side resource-pack channel);
 *        default {@code false}</li>
 * </ul>
 *
 * <p>This loader never throws on malformed input &mdash; it returns
 * {@link Loaded} on success or {@code null} on missing/malformed file. The
 * caller (runtime bootstrap) decides what to do with each outcome.</p>
 */
public final class LmiliJsonLoader {

    /** Resource path of the metadata file (JAR root, alongside {@code plugin.yml}). */
    public static final String RESOURCE_PATH = "lmili.json";

    // Mili start - fix: 畸形 lmili.json 的资源上限。元数据文件正常只有几百字节；
    // 无上限 readAllBytes + 无深度上限递归解析可被病态 jar 用来拖垮启动期。
    /** {@code lmili.json} 最大字节数；超出按畸形元数据处理。 */
    public static final int MAX_BYTES = 256 * 1024;
    /** JSON 最大嵌套深度。 */
    static final int MAX_DEPTH = 32;
    /** 单个字符串字段 / 列表条目的最大长度。 */
    static final int MAX_STRING_LENGTH = 4096;
    /** 单个列表字段的最大条目数。 */
    static final int MAX_LIST_ENTRIES = 1024;
    // Mili end

    private LmiliJsonLoader() {}

    @Nullable
    public static Loaded load(@Nullable final InputStream stream) {
        if (stream == null) return null;
        try (InputStream in = stream) {
            // Mili start - fix: 有界读取，超出上限直接按畸形处理，不整文件吞入内存
            final byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length == 0 || bytes.length > MAX_BYTES) return null;
            // Mili end
            return parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (final Exception ignored) {
            return null;
        }
    }

    @Nullable
    public static Loaded load(@Nullable final ClassLoader loader) {
        if (loader == null) return null;
        try (InputStream in = loader.getResourceAsStream(RESOURCE_PATH)) {
            return load(in);
        } catch (final Exception ignored) {
            return null;
        }
    }

    /**
     * Strict parse: throws {@link InvalidPluginMetadataException} on any rule
     * violation. The runtime bootstrap may call this; the legacy fallback
     * path prefers {@link #parseLenient(String)} which returns {@code null}.
     */
    @NotNull
    public static Loaded parse(@NotNull final String json) {
        // Mili start - fix: 大小上限与已知字段的类型严格校验。改造前类型错误会被
        // 静默降级（如 "conflicts": "xucy.a" 写成字符串时互斥声明整条丢失、
        // "mainClass": 123 时作用域声明消失），插件带着被阉割的声明继续运行
        // （fail-open）。现在已知字段类型错误一律抛 InvalidPluginMetadataException，
        // 由 bootstrap 走与缺失 lmili.json 相同的 enforceDisable 路径。
        // 未知字段仍忽略（向前兼容）；可选字段显式写 null 视为未声明
        // （生成器常见输出，不误杀合法插件）。
        if (json.length() > MAX_BYTES) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "lmili.json exceeds " + MAX_BYTES + " bytes");
        }
        final MiniJson.Obj obj = MiniJson.parseObject(json);
        if (obj == null) throw new InvalidPluginMetadataException(RESOURCE_PATH, "malformed JSON");
        validateKnownFieldTypes(obj);
        // Mili end

        final String idStr = obj.string("id");
        final String name = obj.string("name");
        final String version = obj.string("version");
        final String publisher = obj.string("publisher");
        if (idStr == null || name == null || version == null || publisher == null
                || name.isBlank() || version.isBlank() || publisher.isBlank()) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "missing required field (id/name/version/publisher)");
        }
        final PluginId id;
        try {
            id = PluginId.parse(idStr);
        } catch (final RuntimeException e) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "invalid id '" + idStr + "': " + e.getMessage(), e);
        }

        final String typeStr = obj.string("type");
        final PluginType type;
        if (typeStr == null || typeStr.equalsIgnoreCase("plugin")) {
            type = PluginType.PLUGIN;
        } else if (typeStr.equalsIgnoreCase("addon")) {
            type = PluginType.ADDON;
        } else {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "unknown type '" + typeStr + "'");
        }

        Optional<PluginId> parent = Optional.empty();
        if (type == PluginType.ADDON) {
            final String parentStr = obj.string("parent");
            if (parentStr == null) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "addon '" + id.value() + "' must declare 'parent'");
            }
            try {
                parent = Optional.of(PluginId.parse(parentStr));
            } catch (final RuntimeException e) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "invalid parent id '" + parentStr + "': " + e.getMessage(), e);
            }
        }

        final List<String> deps = trimEntries(obj.stringList("dependencies"));
        // Mili start - fix: 解析细粒度权限声明（"permissions": ["action", ...]）
        final List<String> permissions = trimEntries(obj.stringList("permissions"));
        // Mili end
        final String trustStr = obj.string("trust");
        PluginTrustLevel trust = PluginTrustLevel.UNKNOWN;
        if (trustStr != null) {
            try {
                final PluginTrustLevel declared = PluginTrustLevel.valueOf(trustStr.toUpperCase());
                // Per V2 spec: don't auto-promote to VERIFIED based on metadata.
                if (declared != PluginTrustLevel.VERIFIED) {
                    trust = declared;
                }
            } catch (final IllegalArgumentException ignored) { }
        }

        // §C LMili Required: 解析 schedulerDelegation（未声明 = LMILI_REQUIRED）
        final String delegStr = obj.string("schedulerDelegation");
        final SchedulerDelegation delegation = SchedulerDelegation.parse(delegStr);

        // Mili start - fix: 解析资源包专用线程声明（"resourcePack": true）。
        // 未声明或非布尔值一律按 false 处理（宽容降级，不阻断插件加载）。
        final Boolean resourcePackValue = obj.bool("resourcePack");
        final boolean resourcePack = Boolean.TRUE.equals(resourcePackValue);
        // Mili end

        // Mili start - fix: 解析主类声明（"mainClass"）与互斥/能力声明（conflicts/provides）。
        // mainClass 取值：单个全限定类名、类名数组，或字面量 "all"（全量校验）。
        // 未声明时 mainClasses 为空表，运行时回退到 plugin.yml 的 main-class。
        final String mainClassSingle = obj.string("mainClass");
        final List<String> mainClassList = obj.stringList("mainClass");
        final boolean checkAll;
        final List<String> mainClasses;
        if (mainClassSingle != null && mainClassSingle.equalsIgnoreCase("all")) {
            checkAll = true;
            mainClasses = List.of();
        } else if (mainClassSingle != null && !mainClassSingle.isBlank()) {
            checkAll = false;
            mainClasses = List.of(mainClassSingle);
        } else if (mainClassList != null && !mainClassList.isEmpty()) {
            if (mainClassList.stream().anyMatch(s -> s != null && s.equalsIgnoreCase("all"))) {
                checkAll = true;
                mainClasses = List.of();
            } else {
                checkAll = false;
                mainClasses = List.copyOf(mainClassList);
            }
        } else {
            checkAll = false;
            mainClasses = List.of();
        }

        // Mili start - fix: conflicts 条目大小写不敏感地规范化为 PluginId。
        // 改造前检测侧用严格 parseNullable，"Xucy.WorldEdit" 这类写法解析失败被
        // 静默跳过，互斥声明形同虚设。规范化后仍不是合法 id 的条目属于畸形声明，
        // 直接拒绝（而不是悄悄丢弃一条互斥规则）。
        final List<String> conflicts = normalizeConflictIds(obj.stringList("conflicts"));
        final List<String> provides = trimEntries(obj.stringList("provides"));
        // Mili end
        // Mili end

        return new Loaded(id, name, version, publisher, type, parent,
                deps == null ? List.of() : List.copyOf(deps),
                permissions == null ? List.of() : List.copyOf(permissions),
                trust, delegation, resourcePack, mainClasses, checkAll,
                conflicts == null ? List.of() : List.copyOf(conflicts),
                provides == null ? List.of() : List.copyOf(provides));
    }

    /** Lenient variant: returns {@code null} instead of throwing. */
    @Nullable
    public static Loaded parseLenient(@Nullable final String json) {
        if (json == null || json.isBlank()) return null;
        try { return parse(json); }
        catch (final RuntimeException ignored) { return null; }
    }

    // Mili start - fix: 已知字段类型严格校验（见 parse 头部注释）。
    // resourcePack 保持既有宽容语义（非布尔按未声明，已有回归测试固定该行为，
    // 且它只影响专用线程通道、不涉及互斥/作用域/权限执法）；其余已知字段
    // 类型错误一律拒绝。可选字段为 JSON null 时视为未声明。
    private static void validateKnownFieldTypes(@NotNull final MiniJson.Obj obj) {
        for (final String key : List.of("id", "name", "version", "publisher",
                "type", "parent", "trust", "schedulerDelegation")) {
            final Object v = obj.raw(key);
            if (v != null && !(v instanceof String)) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "field '" + key + "' must be a string");
            }
            if (v instanceof String s && s.length() > MAX_STRING_LENGTH) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "field '" + key + "' exceeds " + MAX_STRING_LENGTH + " characters");
            }
        }
        for (final String key : List.of("dependencies", "permissions", "conflicts", "provides")) {
            validateStringList(obj, key);
        }
        final Object mainClass = obj.raw("mainClass");
        if (mainClass != null && !(mainClass instanceof String)) {
            validateStringList(obj, "mainClass");
        } else if (mainClass instanceof String s && s.length() > MAX_STRING_LENGTH) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "field 'mainClass' exceeds " + MAX_STRING_LENGTH + " characters");
        }
    }

    private static void validateStringList(@NotNull final MiniJson.Obj obj,
                                           @NotNull final String key) {
        final Object v = obj.raw(key);
        if (v == null) return;
        if (!(v instanceof List<?> list)) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "field '" + key + "' must be an array of strings");
        }
        if (list.size() > MAX_LIST_ENTRIES) {
            throw new InvalidPluginMetadataException(RESOURCE_PATH,
                    "field '" + key + "' exceeds " + MAX_LIST_ENTRIES + " entries");
        }
        for (final Object e : list) {
            if (!(e instanceof String s) || s.isBlank() || s.length() > MAX_STRING_LENGTH) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "field '" + key + "' must contain only non-blank strings");
            }
        }
    }

    @Nullable
    private static List<String> trimEntries(@Nullable final List<String> entries) {
        if (entries == null) return null;
        return entries.stream().map(String::trim).toList();
    }

    @Nullable
    private static List<String> normalizeConflictIds(@Nullable final List<String> entries) {
        if (entries == null) return null;
        final java.util.List<String> out = new java.util.ArrayList<>(entries.size());
        for (final String entry : entries) {
            final PluginId normalized = PluginId.tryNormalize(entry);
            if (normalized == null) {
                throw new InvalidPluginMetadataException(RESOURCE_PATH,
                        "conflicts entry '" + entry + "' is not a valid plugin id");
            }
            out.add(normalized.value());
        }
        return out;
    }
    // Mili end

    /**
     * Parsed {@code lmili.json} payload.
     */
    public static final class Loaded {
        private final PluginId id;
        private final String name;
        private final String version;
        private final String publisher;
        private final PluginType type;
        private final Optional<PluginId> parent;
        private final List<String> dependencies;
        // Mili start - fix: lmili.json 声明的细粒度权限动作列表
        private final List<String> permissions;
        private final PluginTrustLevel trust;
        private final SchedulerDelegation delegation;
        private final boolean resourcePack;
        // Mili start - fix: 主类声明范围与互斥/能力声明
        private final List<String> mainClasses;
        private final boolean checkAll;
        private final List<String> conflicts;
        private final List<String> provides;
        // Mili end

        Loaded(@NotNull final PluginId id,
               @NotNull final String name,
               @NotNull final String version,
               @NotNull final String publisher,
               @NotNull final PluginType type,
        @NotNull final Optional<PluginId> parent,
        @NotNull final List<String> dependencies,
        @NotNull final List<String> permissions,
        @NotNull final PluginTrustLevel trust,
               @NotNull final SchedulerDelegation delegation,
               final boolean resourcePack,
               // Mili start - fix: 主类声明范围与互斥/能力声明
               @NotNull final List<String> mainClasses,
               final boolean checkAll,
               @NotNull final List<String> conflicts,
               @NotNull final List<String> provides) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.publisher = publisher;
            this.type = type;
            this.parent = parent;
            this.dependencies = dependencies;
            this.permissions = permissions;
            this.trust = trust;
            this.delegation = delegation;
            this.resourcePack = resourcePack;
            // Mili start - fix: 主类声明范围与互斥/能力声明
            this.mainClasses = mainClasses;
            this.checkAll = checkAll;
            this.conflicts = conflicts;
            this.provides = provides;
            // Mili end
        }

        @NotNull public PluginId id() { return id; }
        @NotNull public String name() { return name; }
        @NotNull public String version() { return version; }
        @NotNull public String publisher() { return publisher; }
        @NotNull public PluginType type() { return type; }
        @NotNull public Optional<PluginId> parentId() { return parent; }
        @NotNull public List<String> dependencies() { return dependencies; }
        /** Mili start - fix: 已声明的细粒度权限动作列表（未声明为空表）。 */
        @NotNull public List<String> permissions() { return permissions; }
        // Mili end
        @NotNull public PluginTrustLevel trust() { return trust; }
        /** §C LMili Required: 调度委托策略（默认 LMILI_REQUIRED） */
        @NotNull public SchedulerDelegation delegation() { return delegation; }

        /**
         * Mili start - fix: 是否申请资源包专用线程通道。
         *
         * <p>声明 {@code "resourcePack": true} 的插件，其资源包相关事件与自定义
         * 工作由 LMili 派发到该插件独占的线程上执行；未声明为 {@code false}。</p>
         */
        public boolean resourcePack() { return resourcePack; }
        // Mili end

        // Mili start - fix: 主类声明（空表表示回退 plugin.yml），checkAll 为全量校验语义
        /** 声明的主类根节点；空表表示未声明，运行时回退到 plugin.yml 的 main-class。 */
        @NotNull public List<String> mainClasses() { return mainClasses; }
        /** 是否为「全量校验」语义（lmili.json 中 mainClass 声明为 all）。 */
        public boolean checkAll() { return checkAll; }
        /** 声明的互斥插件 id 列表（冲突检测用，可为空）。 */
        @NotNull public List<String> conflicts() { return conflicts; }
        /** 声明对外提供的能力名（冲突检测用，可为空）。 */
        @NotNull public List<String> provides() { return provides; }
        // Mili end

        public boolean hasParent() { return parent.isPresent(); }
    }

    // ----------------------------------------------------------------------
    // Minimal JSON parser (LMili metadata only).
    // ----------------------------------------------------------------------

    static final class MiniJson {

        // Mili start - fix: JSON null 哨兵。改造前 readValue 对 null 返回 Java null，
        // 与解析失败同义，任何字段写 null 都让整个文件被判畸形；现在 null 是合法值，
        // 对可选字段等价于未声明（见 validateKnownFieldTypes）。
        static final Object JSON_NULL = new Object();
        // Mili end

        static Obj parseObject(@NotNull final String src) {
            final Parser p = new Parser(src);
            p.skipWhitespace();
            if (p.eof() || p.peek() != '{') return null;
            final Obj obj = p.readObject(0);
            p.skipWhitespace();
            return p.eof() ? obj : null;
        }

        static final class Obj {
            private final java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();

            // Mili start - fix: 原始值访问（JSON null 与缺失都返回 null），供类型校验用
            @Nullable Object raw(@NotNull final String key) {
                final Object v = map.get(key);
                return v == JSON_NULL ? null : v;
            }
            // Mili end

            @Nullable String string(@NotNull final String key) {
                final Object v = map.get(key);
                return v instanceof String s ? s : null;
            }

            @Nullable java.util.List<String> stringList(@NotNull final String key) {
                final Object v = map.get(key);
                if (!(v instanceof java.util.List<?> list)) return null;
                final java.util.List<String> out = new java.util.ArrayList<>(list.size());
                for (final Object e : list) {
                    if (e instanceof String s) out.add(s);
                }
                return out;
            }

            // Mili start - fix: 布尔字段读取（"resourcePack": true）
            @Nullable Boolean bool(@NotNull final String key) {
                final Object v = map.get(key);
                return v instanceof Boolean b ? b : null;
            }
            // Mili end
        }

        private static final class Parser {
            private final String src;
            private int pos;

            Parser(@NotNull final String src) { this.src = src; }

            boolean eof() { return pos >= src.length(); }
            char peek() { return src.charAt(pos); }

            void skipWhitespace() {
                while (!eof() && Character.isWhitespace(src.charAt(pos))) pos++;
            }

            Obj readObject(final int depth) {
                // Mili start - fix: 嵌套深度上限，防病态 JSON 递归爆栈
                if (depth > MAX_DEPTH) return null;
                // Mili end
                final Obj obj = new Obj();
                pos++; // '{'
                skipWhitespace();
                if (!eof() && peek() == '}') { pos++; return obj; }
                while (!eof()) {
                    skipWhitespace();
                    final String key = readString();
                    if (key == null) return null;
                    skipWhitespace();
                    if (eof() || peek() != ':') return null;
                    pos++;
                    skipWhitespace();
                    final Object value = readValue(depth);
                    if (value == null) return null;
                    obj.map.put(key, value);
                    skipWhitespace();
                    if (eof()) return null;
                    final char c = peek();
                    if (c == ',') { pos++; continue; }
                    if (c == '}') { pos++; return obj; }
                    return null;
                }
                return null;
            }

            private Object readValue(final int depth) {
                if (eof()) return null;
                final char c = peek();
                if (c == '"') return readString();
                if (c == '{') return readObject(depth + 1);
                if (c == '[') return readArray(depth + 1);
                if (c == 't' || c == 'f') return readBool();
                // Mili start - fix: 支持 JSON null 字面量
                if (c == 'n' && src.startsWith("null", pos)) {
                    pos += 4;
                    return JSON_NULL;
                }
                // Mili end
                if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
                return null;
            }

            private java.util.List<Object> readArray(final int depth) {
                if (depth > MAX_DEPTH) return null;
                final java.util.List<Object> list = new java.util.ArrayList<>();
                pos++; // '['
                skipWhitespace();
                if (!eof() && peek() == ']') { pos++; return list; }
                while (!eof()) {
                    skipWhitespace();
                    final Object v = readValue(depth);
                    if (v == null) return null;
                    list.add(v);
                    skipWhitespace();
                    if (eof()) return null;
                    final char c = peek();
                    if (c == ',') { pos++; continue; }
                    if (c == ']') { pos++; return list; }
                    return null;
                }
                return null;
            }

            @Nullable private String readString() {
                if (eof() || peek() != '"') return null;
                pos++;
                final StringBuilder sb = new StringBuilder();
                while (!eof()) {
                    final char c = src.charAt(pos++);
                    if (c == '"') return sb.toString();
                    if (c == '\\') {
                        if (eof()) return null;
                        final char esc = src.charAt(pos++);
                        switch (esc) {
                            case '"'  -> sb.append('"');
                            case '\\' -> sb.append('\\');
                            case '/'  -> sb.append('/');
                            case 'b'  -> sb.append('\b');
                            case 'f'  -> sb.append('\f');
                            case 'n'  -> sb.append('\n');
                            case 'r'  -> sb.append('\r');
                            case 't'  -> sb.append('\t');
                            case 'u'  -> {
                                if (pos + 4 > src.length()) return null;
                                final String hex = src.substring(pos, pos + 4);
                                pos += 4;
                                try { sb.append((char) Integer.parseInt(hex, 16)); }
                                catch (final NumberFormatException e) { return null; }
                            }
                            default -> { return null; }
                        }
                    } else {
                        sb.append(c);
                    }
                }
                return null;
            }

            private Boolean readBool() {
                if (src.startsWith("true", pos))  { pos += 4; return Boolean.TRUE; }
                if (src.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
                return null;
            }

            private Object readNumber() {
                final int start = pos;
                if (!eof() && peek() == '-') pos++;
                while (!eof() && (Character.isDigit(src.charAt(pos))
                        || src.charAt(pos) == '.'
                        || src.charAt(pos) == 'e'
                        || src.charAt(pos) == 'E'
                        || src.charAt(pos) == '+'
                        || src.charAt(pos) == '-')) {
                    pos++;
                }
                final String num = src.substring(start, pos);
                if (num.contains(".") || num.contains("e") || num.contains("E")) {
                    try { return Double.parseDouble(num); } catch (final Exception e) { return null; }
                }
                try { return Long.parseLong(num); } catch (final Exception e) { return null; }
            }
        }
    }
}