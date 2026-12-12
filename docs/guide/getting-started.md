# 快速开始

需要 **JDK 25**。

## 从源码构建

```bash
# 首次构建：应用 paperweight 补丁（拉取 Folia 基线，commit 见 gradle.properties 的 foliaRef）
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# 构建 paperclip 产物（finalizedBy embedServerInPaperclip）
./gradlew :lmili-server:createPaperclipJar

# 本地起服验收
./gradlew :lmili-server:runPaperclip

# 测试
./gradlew :lmili-server:test
./gradlew :lmili-api:test
```

产物名形如 `lmili-paperclip-26.2-R0.1.jar`。构建使用 paperweight（fork 为
`hyacinthusweight`）+ paperclip（`hyacinthusclip`）。

::: tip
低配机器建议追加 `--offline --no-daemon -Dorg.gradle.jvmargs="-Xmx1400m -XX:+UseG1GC"`。
`:lmili-server:compileTestJava` 存在与当前改动无关的既有失败项，不要用它的结果判断补丁是否正确。
:::

## 版本与构建坐标

| 项 | 值 |
| --- | --- |
| 项目版本 | `26.2-R0.1`（`gradle.properties` → `version`） |
| group | `io.github.xucy10` |
| Minecraft | 26.2（`mcVersion=26.2`） |
| Java toolchain | 25 |
| API 发布坐标 | `io.github.xucy10:lmili-api` |

## 配置

单一 TOML 文件 `lmili_config.toml`，共 **80 个模块**、七类：`experiment`、`fixes`、
`function`、`misc`、`nexus`、`optimizations`、`unsupported`。首次启动导出全量模板
`lmili_global_config.example.toml`（含每个键的默认值与中文说明，仅在文件不存在时生成）。

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `experiment.region_tick_pool.chunk-parallel-mode` | `parallel` | `serial` 保持 Folia 原版时序 |
| `experiment.region_tick_pool.worker-count` | `0` = CPU−1（最小 2） | worker 线程总数 |
| `experiment.region_tick_pool.use-unified-runtime` | `true` | 关闭退回旧贪心分发路径且指标链断开 |

详见[配置格式说明](/CONFIG_FORMAT)。

## 命令速查

| 命令 | 用途 |
| --- | --- |
| `/pluginid list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status <id>` | 插件身份查询与状态切换（`/pld` 是别名） |
| `/bar tps\|memory\|region` | TPS / 内存 / 区域信息条 |
| `/control status\|components\|schedulermode\|ioworkers\|parallel\|throttle\|degrade\|restore\|rollback\|audit` | 运行时控制树（读 `lmili.control.read`，写 `lmili.control.write`） |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean\|reset-comments` | 配置管理 |
| `/tpsstability status\|enable\|disable\|reset` | TPS 稳定器状态与开关 |
| `/nexusdiag` | Nexus 客户端通道诊断 |

## 写插件之前

插件 JAR 根目录必须有 `lmili.json`（与 `plugin.yml` 并列），缺文件或字段不合法会在
enable 阶段被强制禁用。接入步骤、调度 API 用法与常见坑见
[核心插件开发指南](/LMili核心插件开发指南)；示例工程在仓库的
`lmili-api-dev/example/LMiliTestPlugin`。

::: warning Maven Central 版本滞后
中央已发布的 `lmili-api 26.2-R0.1`（2026-08-14）早于 `CancellableTask` 与
`UnifiedSchedulerAPI` 的引入，引用它们会 `NoClassDefFoundError`。开发指南中写的坐标
版本请先到中央核对实际发布情况，解析不到或缺类时改用本地 `:lmili-api` 产物。
:::
