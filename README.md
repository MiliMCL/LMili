<div align="center">

<img src="public/image/Mili/1787378660721.jpg" alt="LMili Logo" width="420">

# LMili（米粒）

**基于 Folia 区域线程模型的 Minecraft 服务端核心**
统一调度 · 插件身份 · 区域内并行

[中文](README.md) · [English](README_EN.md)

<img src="https://img.shields.io/badge/Minecraft-26.3-4CAF50?style=flat-square" alt="Minecraft 26.3">
<img src="https://img.shields.io/badge/JDK-25+-FF9800?style=flat-square" alt="JDK 25+">
<img src="https://img.shields.io/badge/License-GPL--3.0-2196F3?style=flat-square" alt="GPL-3.0">
<img src="https://img.shields.io/badge/API-lmili--api-LGPL--3.0-00BCD4?style=flat-square" alt="lmili-api LGPL-3.0">

</div>

---

LMili 在 Folia 的区域线程模型之上做三件事：把插件任务收敛到一套统一调度、给每个插件一个可核验的身份、把区域内的 chunk / 实体 / 自然生成 tick 并行化。目标是让区域线程模型重新变得可写、可观测、可干预。

> 上游链：Minecraft → Paper → Folia → **LMili**
> 包名 `fun.bm.mili` ｜ 仓库 [MiliMCL/LMili](https://github.com/MiliMCL/LMili) ｜ API 坐标 `io.github.xucy10:lmili-api`

## 设计要点

| | |
| --- | --- |
| **统一调度** | 所有插件任务经 `Mili.scheduler()` / `UnifiedSchedulerAPI` 提交：同步任务落全局 tick 线程，异步任务走统一 worker，位置 / 实体任务路由进对应 region。插件禁止自建线程，任务总量、配额与归属由此可查。 |
| **插件身份** | 插件 JAR 根目录必须提供 `lmili.json`（规范 ID、类型、调度委托）。缺失或不合法的插件在 enable 阶段被禁用并打印原因；身份注册后才有调度域与资源配额。 |
| **Bukkit 兼容桥** | 既有插件的 `Bukkit.getScheduler().runTask*` 不失效：同步系列转投全局 tick 线程，异步系列转统一 worker，句柄随插件卸载清理。这是兼容路径，不是推荐写法。 |
| **区域内并行** | region 内 chunk slice、实体、自然生成检查恒并行执行，没有模式开关。跨 chunk 的 tick 时序与 Folia 原版不再严格一致，依赖跨 chunk 时序的玩法（典型：跨 chunk 红石同步）请先实测。 |
| **中央协调器** | TPS 采样、IO 反馈、自适应切片与策略广播按依赖拓扑装配，经 `/control` 暴露给运维。 |

行为契约见[保真契约矩阵](docs/FIDELITY_MATRIX.md)，验证方法见[基准测试方法论](docs/BENCHMARK_METHODOLOGY.md)。

## 性能数据

同一台机器、同一世界（平坦、固定种子、视距 / 模拟距离 8）、每点 50 只僵尸、bot 间距 1024 格、单区域、5 分钟：

| bot | TPS | spark |
| ---: | ---: | --- |
| 20 | 19.95 | [AZtgIF6iRi](https://spark.lucko.me/AZtgIF6iRi) |
| 50 | 约 12.7 | [x9m42uIZEz](https://spark.lucko.me/x9m42uIZEz) |
| 100 | 约 5.4 | [0BdKtSulAk](https://spark.lucko.me/0BdKtSulAk) |

说明：这是单次运行数据，不是三次对照的中位数；bot 全部落在同一 region 内，测的是区域内并行，Folia 的多区域并行没有被这套方法触发；100 bot 时实体累积到约 11.9k（名义 10k）。不同机器、世界与插件组合的结果会有差异，请以自己的实测为准。

## 快速开始

需要 JDK 25。从 [Releases](https://github.com/MiliMCL/LMili/releases) 下载 paperclip jar 后直接运行：

```bash
java -Xms2G -Xmx6G -jar lmili-26.3-paperclip.jar nogui
```

首次启动生成配置 `lmili_config/lmili_config.toml`。插件放入 `plugins/`，每个插件都需要 `lmili.json`（见下）。

从源码构建：

```bash
# 应用 paperweight 补丁（拉取 Folia 基线，commit 见 gradle.properties 的 foliaRef）
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# 构建 paperclip 产物
./gradlew :lmili-server:createPaperclipJar

# 本地起服验收
./gradlew :lmili-server:runPaperclip
```

## 插件开发

### `lmili.json`（硬性门槛）

放在插件 JAR 根目录，与 `plugin.yml` 并列。缺文件、必填字段不全或 ID 不合法，插件会在 enable 阶段被禁用。

```json
{
  "id": "publisher.plugin",
  "name": "My Plugin",
  "version": "1.0.0",
  "publisher": "publisher",
  "schedulerDelegation": "LMILI_REQUIRED"
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `id` | 是 | `publisher.plugin` 两段式（可再叠加 `.addon`），严格小写，每段 `[a-z0-9][a-z0-9._-]*`，UTF-8 不超过 255 字节 |
| `name` / `version` / `publisher` | 是 | 名称、版本（建议 SemVer）、发布者 ID |
| `type` | 否 | `plugin`（默认）或 `addon`；addon 另需 `parent` |
| `dependencies` | 否 | 需要的 addon ID 列表 |
| `schedulerDelegation` | 否 | 唯一合法值 `LMILI_REQUIRED`，历史值一律映射为它 |

放行未适配插件：配置 `misc.disable-check.disable-mili-compatibility-check = true` 时跳过 `lmili.json` 准入检查，只警告放行（冲突检测仍生效，风险自担）。

示例工程：[lmili-api-dev/example/LMiliTestPlugin](lmili-api-dev/example/LMiliTestPlugin)

### 调度 API

```java
// 兼容检查（非标准启动路径下 scheduler 可能为 Noop，探测用它）
if (Mili.isSupported()) { /* ... */ }

// 全局异步 / 延迟
Mili.scheduler().runAsync(() -> { /* IO、阻塞操作 */ });
CancellableTask handle = Mili.scheduler().runDelayedCancellable(this::doWork, 5, TimeUnit.SECONDS);
handle.cancel();

// 位置 / 实体任务，路由进对应 region
Mili.scheduler().runAt(location, ctx -> { /* 在该位置所在 region 执行 */ });
Mili.scheduler().forEntity(entity).run(ctx -> {
    Entity e = ctx.getEntity(); // 实体消失时抛 EntityOrphanedException（受检异常）
});

// 插件维度调度器（带配额与指标）
PluginScheduler ps = UnifiedSchedulerAPI.forCurrentPlugin();
```

要点：插件不得自建线程；同步任务默认 5ms 超时、禁止嵌套同步，超时返回 `SyncTaskResult.Failure` 而非阻塞调用方。公共调度器在加载任何插件之前就已注册，`load: STARTUP` 与 `load: POSTWORLD` 插件在 `onEnable` 里都能直接提交任务。

完整说明：[核心插件开发指南](docs/LMili核心插件开发指南.md) · [统一调度 API 参考](docs/UNIFIED_SCHEDULER_API.md) · [插件身份系统](docs/Plugin-Identity-System-zh.md)

## 配置

单一 TOML 文件 `lmili_config/lmili_config.toml`，模块源码在 `lmili-server/src/main/java/fun/bm/mili/config/modules/`（experiment / fixes / function / misc / nexus / optimizations / unsupported 七类）。

- 默认配置即压测配置：全部模块与优化默认启用，唯区域格式默认 `MCA`（`o_linear` 默认禁用，需要时改 `misc.region_format.format`）。
- `@ConfigInfo` 声明取值约束，越界值改回默认并记 WARN；`@HotReloadUnsupported` 字段热重载只改磁盘、不改运行态。
- 首次启动导出全量模板 `lmili_global_config.example.toml`，含每个键的默认值与中文说明。

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `experiment.region_tick_pool.worker-count` | `0` = CPU−1（最小 2，显式值同样 clamp） | 并行 worker 线程数 |
| `misc.region_format.format` | `MCA` | 区域文件格式；`O_LINEAR` 为可选格式 |
| `misc.disable-check.disable-mili-compatibility-check` | `false` | `true` 时跳过 `lmili.json` 准入检查，只警告放行 |

详见[配置格式说明](docs/CONFIG_FORMAT.md)。

## 命令速查

| 命令 | 用途 |
| --- | --- |
| `/pluginid list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status <id>` | 插件身份查询与状态切换（别名 `/pld`） |
| `/bar tps\|memory\|region` | TPS / 内存 / 区域信息条 |
| `/control status\|components\|throttle\|degrade\|restore\|rollback\|audit` | 运行时控制（读 `lmili.control.read`，写 `lmili.control.write`） |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean` | 配置管理 |
| `/tpsstability status\|enable\|disable\|reset` | TPS 稳定器 |
| `/miperf`、`/portal`、`/nexusdiag` | 性能采样 / 传送门配对 / Nexus 诊断 |

## Nexus（可选）

服务端—客户端协同通道：Fabric 客户端 Mod 在 [`nexus-client/`](nexus-client/)，频道 `lmili:nexus`，默认拒绝、能力位双向声明。插件侧入口 `Nexus.get()` / `NexusApi`。文档：[docs/nexus/](docs/nexus/README.md)

## 目录结构

```
LMili/
├── lmili-api/          # 插件编译期 API，发布到 Maven Central
├── lmili-server/       # 服务端核心
│   ├── src/main/java/fun/bm/mili/   # 调度、身份、配置、命令、nexus
│   └── minecraft-patches/ paper-patches/   # paperweight 补丁（生成树不入库）
├── lmili-api-dev/      # API 示例工程
├── nexus-client/       # Fabric 客户端 Mod（独立 Gradle 工程）
├── docs/               # 项目文档
└── gradle.properties   # 版本、mcVersion、foliaRef
```

改生成树代码后，用 `./gradlew :lmili-server:rebuildAllServerPatches` 导出补丁再提交；自有改动以 `// Mili start` / `// Mili end` 包裹。详见[补丁维护指南](docs/PATCH_MAINTENANCE_GUIDE.md)。

## 文档

| 文档 | 内容 |
| --- | --- |
| [项目介绍](docs/LMili项目介绍.md) | 定位、模块职责、构建坐标 |
| [架构速查 WIKI](docs/WIKI.md) | 架构卡片、启动顺序、常见坑 |
| [核心插件开发指南](docs/LMili核心插件开发指南.md) | 从零写一个 LMili 原生插件 |
| [统一调度 API 参考](docs/UNIFIED_SCHEDULER_API.md) | 签名、约束、兼容桥 |
| [插件身份系统](docs/Plugin-Identity-System-zh.md) | 状态机、校验、冲突 |
| [配置格式说明](docs/CONFIG_FORMAT.md) | TOML、约束注解与自愈 |
| [补丁维护指南](docs/PATCH_MAINTENANCE_GUIDE.md) | 导出流程与上游升级 |
| [CHANGELOG](CHANGELOG.md) | 变更记录 |

## 许可与归属

核心代码 GPL-3.0（继承 Folia / Paper，见 [licenses/GPL.md](licenses/GPL.md)），贡献者可选用 MIT（[licenses/MIT.md](licenses/MIT.md)）。发布到 Maven Central 的 `lmili-api` 为 LGPL-3.0。上游作者与社区（PaperMC、Folia、Leaves、Luminol）的贡献属于各自项目。
