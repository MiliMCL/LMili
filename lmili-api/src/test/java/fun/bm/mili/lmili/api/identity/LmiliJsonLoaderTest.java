package fun.bm.mili.lmili.api.identity;

import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LmiliJsonLoaderTest {

    @Test
    void parsesMinimalPluginJson() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals("xucy.mili", loaded.id().value());
        assertEquals("Mili", loaded.name());
        assertEquals("1.0.0", loaded.version());
        assertEquals("xucy", loaded.publisher()); // publisher segment
        assertEquals(PluginType.PLUGIN, loaded.type());
        assertFalse(loaded.hasParent());
    }

    @Test
    void parsesAddonJson() {
        final String json = """
                {
                  "id": "xucy.mili.market",
                  "name": "Mili Market",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "type": "addon",
                  "parent": "xucy.mili"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(PluginType.ADDON, loaded.type());
        assertTrue(loaded.hasParent());
        assertEquals(Optional.of(PluginId.parse("xucy.mili")), loaded.parentId());
    }

    @Test
    void rejectsAddonWithoutParent() {
        final String json = """
                {
                  "id": "xucy.mili.market",
                  "name": "Market",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "type": "addon"
                }
                """;
        assertThrows(InvalidPluginMetadataException.class, () -> LmiliJsonLoader.parse(json));
    }

    @Test
    void rejectsAddonWithMismatchedParent() {
        final String json = """
                {
                  "id": "xucy.mili.market",
                  "name": "Market",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "type": "addon",
                  "parent": "xucy.unknown"
                }
                """;
        // Parser accepts it (it parses), but PluginIdentity.of() would reject on build.
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(PluginId.parse("xucy.unknown"), loaded.parentId().orElseThrow(AssertionError::new));
        // Constructing the PluginIdentity surfaces the mismatch.
        assertThrows(fun.bm.mili.lmili.api.identity.exception.InvalidAddonParentException.class,
                () -> PluginIdentity.of(
                        loaded.id(), loaded.name(), loaded.version(), loaded.publisher(),
                        loaded.type(), loaded.parentId(), "lmili.json", null));
    }

    @Test
    void rejectsMissingRequiredFields() {
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse("{\"name\":\"x\",\"version\":\"1\",\"publisher\":\"x\"}"));
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse("{\"id\":\"a.b\",\"version\":\"1\",\"publisher\":\"x\"}"));
    }

    @Test
    void rejectsInvalidId() {
        // Mixed case → rejected.
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(
                        "{\"id\":\"Xucy.Mili\",\"name\":\"x\",\"version\":\"1\",\"publisher\":\"x\"}"));
    }

    @Test
    void rejectsUnknownType() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "x",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "type": "weird"
                }
                """;
        assertThrows(InvalidPluginMetadataException.class, () -> LmiliJsonLoader.parse(json));
    }

    @Test
    void ignoresFakeVerifiedTrust() {
        // V2: presence of "trust": "VERIFIED" must NOT auto-promote.
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "x",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "trust": "VERIFIED"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(PluginTrustLevel.UNKNOWN, loaded.trust());
    }

    @Test
    void resourcePathIsJarRoot() {
        assertEquals("lmili.json", LmiliJsonLoader.RESOURCE_PATH);
        assertFalse(LmiliJsonLoader.RESOURCE_PATH.startsWith("/"));
    }

    @Test
    void loadFromStreamHandlesNull() {
        assertNull(LmiliJsonLoader.load((java.io.InputStream) null));
    }

    @Test
    void loadFromStreamHandlesEmpty() {
        assertNull(LmiliJsonLoader.load(new ByteArrayInputStream(new byte[0])));
    }

    @Test
    void loadFromClassLoaderFindsRootFile() {
        final String json = """
                {"id":"test.cl","name":"Test","version":"0.1","publisher":"test"}""";
        final java.util.Map<String, byte[]> resources = new java.util.HashMap<>();
        resources.put("lmili.json", json.getBytes());
        final ClassLoader cl = new ResourceOnlyClassLoader(getClass().getClassLoader(), resources);
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.load(cl);
        assertNotNull(loaded);
        assertEquals("test.cl", loaded.id().value());
    }

    @Test
    void resourcePackDeclDefaultsToFalse() {
        final String json = """
                {"id":"xucy.mili","name":"Mili","version":"1.0.0","publisher":"xucy"}
                """;
        assertFalse(LmiliJsonLoader.parse(json).resourcePack());
    }

    @Test
    void resourcePackDeclParsesTrue() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "resourcePack": true
                }
                """;
        assertTrue(LmiliJsonLoader.parse(json).resourcePack());

        // Mili start - fix: 非布尔声明按未声明处理（宽容降级，不阻断加载）
        final String nonBool = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "resourcePack": "yes"
                }
                """;
        assertFalse(LmiliJsonLoader.parse(nonBool).resourcePack());
        // Mili end
    }

    @Test
    void parsesSingleMainClassDeclaration() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "mainClass": "com.example.MyPlugin"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(java.util.List.of("com.example.MyPlugin"), loaded.mainClasses());
        assertFalse(loaded.checkAll(), "单个主类声明不是全量语义");
    }

    @Test
    void parsesMainClassArrayDeclaration() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "mainClass": ["com.example.MyPlugin", "com.example.Listener"]
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(java.util.List.of("com.example.MyPlugin", "com.example.Listener"),
                loaded.mainClasses());
        assertFalse(loaded.checkAll());
    }

    @Test
    void parsesMainClassAllLiteral() {
        final String single = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "mainClass": "all"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(single);
        assertTrue(loaded.checkAll(), "字面量 all 表示全量校验");
        assertTrue(loaded.mainClasses().isEmpty(), "all 语义下不保留根类列表");

        final String arrayForm = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "mainClass": ["com.example.MyPlugin", "all"]
                }
                """;
        assertTrue(LmiliJsonLoader.parse(arrayForm).checkAll(),
                "数组中出现 all 也按全量语义处理");
    }

    @Test
    void parsesConflictsAndProvidesDeclarations() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy",
                  "conflicts": ["xucy.worldedit"],
                  "provides": ["custom-item-registry"]
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertEquals(java.util.List.of("xucy.worldedit"), loaded.conflicts());
        assertEquals(java.util.List.of("custom-item-registry"), loaded.provides());
    }

    @Test
    void absentMainClassFallsBackToEmptyRoots() {
        final String json = """
                {
                  "id": "xucy.mili",
                  "name": "Mili",
                  "version": "1.0.0",
                  "publisher": "xucy"
                }
                """;
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertTrue(loaded.mainClasses().isEmpty(), "未声明时应由运行时回退 plugin.yml");
        assertFalse(loaded.checkAll());
        assertTrue(loaded.conflicts().isEmpty());
        assertTrue(loaded.provides().isEmpty());
    }

    @Test
    void explicitNullOptionalFieldsAreTreatedAsAbsent() {
        // 生成器常见输出：可选字段写 null 不得让整个文件被判畸形
        final String json = "{\"id\":\"xucy.mili\",\"name\":\"Mili\",\"version\":\"1.0.0\","
                + "\"publisher\":\"xucy\",\"mainClass\":null,\"conflicts\":null,"
                + "\"provides\":null,\"dependencies\":null,\"permissions\":null,"
                + "\"type\":null,\"parent\":null,\"resourcePack\":null}";
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(json);
        assertTrue(loaded.mainClasses().isEmpty());
        assertTrue(loaded.conflicts().isEmpty());
        assertFalse(loaded.resourcePack());
    }

    @Test
    void wrongFieldTypesAreRejectedNotSilentlyDropped() {
        // 类型错误静默降级会让互斥/作用域/权限声明整条丢失（fail-open），必须拒绝
        final String base = "{\"id\":\"xucy.mili\",\"name\":\"Mili\",\"version\":\"1.0.0\","
                + "\"publisher\":\"xucy\",";
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(base + "\"conflicts\":\"xucy.a\"}"));
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(base + "\"mainClass\":123}"));
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(base + "\"permissions\":[42]}"));
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(base + "\"schedulerDelegation\":123}"));
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(base + "\"provides\":[\"  \"]}"));
    }

    @Test
    void conflictsEntriesAreCaseInsensitivelyNormalized() {
        final String json = "{\"id\":\"xucy.mili\",\"name\":\"Mili\",\"version\":\"1.0.0\","
                + "\"publisher\":\"xucy\",\"conflicts\":[\"Xucy.WorldEdit\"]}";
        assertEquals(java.util.List.of("xucy.worldedit"),
                LmiliJsonLoader.parse(json).conflicts());
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse("{\"id\":\"xucy.mili\",\"name\":\"Mili\","
                        + "\"version\":\"1.0.0\",\"publisher\":\"xucy\","
                        + "\"conflicts\":[\"not a plugin id!\"]}"),
                "无法规范化的 conflicts 条目属于畸形声明，不得静默丢弃");
    }

    @Test
    void oversizedAndDeeplyNestedJsonAreRejected() {
        final String huge = "{\"id\":\"xucy.mili\",\"name\":\"" + "x".repeat(300_000)
                + "\",\"version\":\"1\",\"publisher\":\"xucy\"}";
        assertThrows(InvalidPluginMetadataException.class, () -> LmiliJsonLoader.parse(huge));

        final StringBuilder deep = new StringBuilder(
                "{\"id\":\"xucy.mili\",\"name\":\"Mili\",\"version\":\"1\",\"publisher\":\"xucy\",\"x\":");
        deep.append("[".repeat(64)).append("]".repeat(64)).append("}");
        assertThrows(InvalidPluginMetadataException.class,
                () -> LmiliJsonLoader.parse(deep.toString()));
    }

    private static final class ResourceOnlyClassLoader extends ClassLoader {
        private final java.util.Map<String, byte[]> resources;

        ResourceOnlyClassLoader(final ClassLoader parent,
                                final java.util.Map<String, byte[]> resources) {
            super(parent);
            this.resources = resources;
        }

        @Override
        public java.io.InputStream getResourceAsStream(final String name) {
            final byte[] bytes = resources.get(name);
            return bytes == null ? null : new ByteArrayInputStream(bytes);
        }
    }
}