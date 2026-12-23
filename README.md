<div align="center">

  <img src="public/image/Mili/1787378660721.jpg" alt="LMili Logo" width="420">

  # LMili（米粒）

  **基于 Folia 区域线程模型的 Minecraft 26.2 服务端核心**——统一的调度权威、可核验的插件身份、可观测可干预的运行时。

  [中文](README.md) · [English](README_EN.md)

  <img src="https://img.shields.io/badge/Minecraft-26.2-4CAF50?style=flat-square" alt="Minecraft 26.2">
  <img src="https://img.shields.io/badge/JDK-25+-FF9800?style=flat-square" alt="JDK 25+">
  <img src="https://img.shields.io/badge/Folia--Ref-57f643f-9C27B0?style=flat-square" alt="foliaRef">
  <img src="https://img.shields.io/badge/License-GPL--3.0-2196F3?style=flat-square" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/API-lmili--api-LGPL--3.0-00BCD4?style=flat-square" alt="lmili-api LGPL-3.0">

</div>

---

## 它解决什么问题

Folia 把世界 tick 拆成区域并行，却同时抽空了「主线程」这个概念：`CraftScheduler` 直接抛
`UnsupportedOperationException`，插件既有的 `runTask*` 写法全部失效；官方的 region/Entity 调度是双回调风格，
写起来容易漏掉实体已消失的分支。更关键的是，一旦允许插件自建线程池或绕过调度器，服务端的任务总量、
配额和归属就都无从谈起。

LMili 的应对是四层，层层收敛到同一个目标：**让区域线程模型重新变得可写、可观测、可干预。**

| | 层级 | 做什么 |
| --- | --- | --- |
| **01** | **统一调度权威** | 所有插件任务只能经 `Mili.scheduler()` / `UnifiedSchedulerAPI` 提交。同步任务落在全局 tick 线程（唯一的全局串行点），异步任务走统一 worker，位置/实体任务路由进对应 region。不存在第二套调度器。 |
| **02** | **插件身份系统** | JAR 根目录必须提供 `lmili.json`，声明规范 ID、类型与调度委托。没有它的插件会被**强制禁用**并打印原因；身份注册后才有调度域、资源配额与权限上下文。 |
| **03** | **Bukkit 兼容桥** | 既有插件的 `Bukkit.getScheduler().runTask*` 并不失效：同步系列转投全局 tick 线程、异步系列转统一 worker，并补上句柄与随插件卸载清理的能力。兼容路径，不是推荐写法。 |
| **04** | **中央协调器** | TPS 采样、IO 反馈环、自适应切片、策略广播按依赖拓扑序装配，经 `/control` 暴露给运维，插件侧通过 `Coordinator` 接口受限访问。 |

> **上游链**：Minecraft → Paper → Folia → **LMili** 
> **包名** `fun.bm.mili` ｜ **仓库** [MiliMCL/LMili](https://github.com/MiliMCL/LMili)（分支 `ver/26.2`）｜ **坐标** `io.github.xucy10:lmili-api`

---

## 两种可切换的产品身份

由 `experiment.region_tick_pool.chunk-parallel-mode` 一个开关切换定位，行为契约见
[保真契约矩阵](docs/FIDELITY_MATRIX.md)，验证方法见[基准测试方法论](docs/BENCHMARK_METHODOLOGY.md)。

| 模式 | 身份 | 适合 |
| --- | --- | --- |
| `serial` | 更省线程的 Folia：region 内 tick 语义与原版一致 | 红石 / 技术服 / 重度依赖跨 chunk 时序的插件 |
| `parallel`（默认） | region 内 chunk 并行 tick 的新服务端 | 高密度主世界的大型生存服 |

---

## 快速开始

需要 JDK 25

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

产物名形如 `lmili-paperclip-26.2-R0.1.jar`。构建使用 paperweight（fork 为 `hyacinthusweight`）+
paperclip（`hyacinthusclip`）。

> 低配机器建议追加 `--offline --no-daemon -Dorg.gradle.jvmargs="-Xmx1400m -XX:+UseG1GC"`。
> `:lmili-server:compileTestJava` 存在与当前改动无关的既有失败项，不要用它的结果判断补丁是否正确。

---

## 插件接入

### 硬性门槛：`lmili.json`

插件 JAR 根目录必须有 `lmili.json`（与 `plugin.yml` 并列）。缺文件、必填字段不全或 ID 不合法，
插件会在 enable 阶段被禁用；`schedulerDelegation` 的历史值一律映射为 `LMILI_REQUIRED`。

```json
{
  "id": "xucy.mili.test",
  "name": "LMili Test Plugin",
  "version": "1.0.0",
  "publisher": "xucy",
  "type": "plugin",
  "dependencies": [],
  "schedulerDelegation": "LMILI_REQUIRED"
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `id` | 是 | 规范 ID，见下方规则 |
| `name` | 是 | 插件名字 |
| `version` | 是 | 建议 SemVer |
| `publisher` | 是 | 发布者 ID（当前仅作为元数据） |
| `type` | 否 | `plugin`（默认）或 `addon` |
| `parent` | addon 必填 | 合法的双段 ID；加载器不强制等于 `id.parentId()`，由调用方自行校验 |
| `dependencies` | 否 | 该插件需要的 addon ID 列表（自由格式） |
| `trust` | 否 | 声明的信任级别；运行期一律从 `UNKNOWN` 起步，不会因声明自动升级 |
| `schedulerDelegation` | 否 | **唯一合法值 `LMILI_REQUIRED`**（历史值都被映射为它） |
| `resourcePack` | 否 | `true` 表示为该插件单独开一条资源包线程通道，默认 `false` |

**ID 规则**：`publisher.plugin`（可再叠加 `.addon` 段），每段匹配 `[a-z0-9][a-z0-9._-]*`，至少两段，
UTF-8 长度不超过 255 字节，**严格小写**。`parse()` 不做静默改写；`normalize()` / `tryNormalize()`
只服务于遗留命名映射与调度 API 未解析出 ID 时的兜底，**不是准入路径**。

`plugin.yml` 的 `mili-supported: true` 是**信息性标记**，不影响能否加载，也不影响能否调用 `Mili.scheduler()`。
示例工程见 [lmili-api-dev/example/LMiliTestPlugin](lmili-api-dev/example/LMiliTestPlugin)。

### 调度 API 速览

```java
// 兼容检查：启动早期 scheduler 是 Noop，探测必须用它
if (Mili.isSupported()) { ... }

// 全局异步 / 延迟
Mili.scheduler().runAsync(() -> { /* IO、阻塞操作 */ });
CancellableTask handle = Mili.scheduler().runDelayedCancellable(() -> doWork(), 5, TimeUnit.SECONDS);
handle.cancel();

// 位置 / 实体（挂起式，写在虚拟线程上，看起来像同步代码）
Mili.scheduler().forEntity(entity).run(ctx -> {
    Entity e = ctx.getEntity();          // 实体消失时抛 EntityOrphanedException
    Player p = ctx.withEntity(ent -> (Player) ent);
});
Mili.scheduler().runAt(location, ctx -> { /* 在该位置所在 region 执行 */ });

// 跨 region 挂起等待
String s = ctx.awaitCrossRegion(otherLoc, c -> ((Player) c.getEntity()).getName());

// 插件维度调度器（带配额与指标）
PluginScheduler ps = UnifiedSchedulerAPI.forCurrentPlugin();
SyncTaskResult<T> r = ps.runSync(() -> cache.get(key), SyncTaskConstraints.LENIENT);

// 周期 / 固定速率（Threading 系列）
PluginScheduler sched = Threading.scheduler(Threading.spec(pluginId, "worker"));
sched.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
```

要点：

- `EntityOrphanedException` 是**受检异常**；`forEntity(...).run(consumer)` 的 `Consumer` 不声明它，
  因此要在回调里先 `ctx.getEntity()` / `checkAlive()` 让 catch 合法。
- 同步任务默认 5ms 超时（`SyncTaskConstraints.DEFAULT`），禁止嵌套同步；超时/失败返回
  `SyncTaskResult.Failure` 而非阻塞调用方。
- 插件不得自建线程；确实需要时用 `SafeThread.create(owner, target, purpose)`，它会注册进监控并在插件禁用时中断。

完整说明见 [核心插件开发指南](docs/LMili核心插件开发指南.md) 与
[统一调度 API 参考](docs/UNIFIED_SCHEDULER_API.md)。

---

## 命令速查

命令由 Leaves 风格命令树注册到调度器根（`/pld` 是 `/pluginid` 的别名）：

| 命令 | 用途 |
| --- | --- |
| `/pluginid list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status <id>` | 插件身份查询与状态切换 |
| `/bar tps\|memory\|region` | TPS / 内存 / 区域信息条 |
| `/control status\|components\|schedulermode\|ioworkers\|parallel\|throttle\|degrade\|restore\|rollback\|audit` | 运行时控制树（读 `lmili.control.read`，写 `lmili.control.write`） |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean\|reset-comments` | 配置管理（命令名 = 模块名 + `config`） |
| `/tpsstability status\|enable\|disable\|reset` | TPS 稳定器状态与开关 |
| `/miperf`、`/portal` | 性能采样 / 传送门配对 |
| `/nexusdiag` | Nexus 客户端通道诊断 |

---

## 配置

单一 TOML 文件 `lmili_config.toml`，模块源码位于 `lmili-server/src/main/java/fun/bm/mili/config/modules/`，
分七类共 **80 个模块**：`experiment`、`fixes`、`function`、`misc`、`nexus`、`optimizations`、`unsupported`。

- `@ConfigInfo(name=..., comments=..., range={min,max}, choices={...})` 声明取值约束；越界值改回默认并记一条 WARN，诊断清单上限 50 条。
- `@HotReloadUnsupported` 字段热重载时只改磁盘、不改运行态。
- 首次启动导出全量模板 `lmili_global_config.example.toml`（含每个键的默认值与中文说明，仅在文件不存在时生成）。

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `experiment.region_tick_pool.chunk-parallel-mode` | `parallel` | `serial` 保持 Folia 原版时序 |
| `experiment.region_tick_pool.worker-count` | `0` = CPU−1（最小 2） | worker 线程总数 |
| `experiment.region_tick_pool.use-unified-runtime` | `true` | 关闭退回旧贪心分发路径且指标链断开 |

详见 [配置格式说明](docs/CONFIG_FORMAT.md)。

---

## Nexus · 服务端—客户端协同通道

可选的插件式通道：MC 26.2 Fabric 客户端 Mod 在 [`nexus-client/`](nexus-client/)（独立 Gradle 工程），
协议主版本 2、次版本 2，频道 `lmili:nexus`。服务端提供计算、区块智能、媒体、事件、通知、资源包、透传等服务，
默认拒绝、能力位双向声明。插件侧入口是 `Nexus.get()` / `NexusApi`。

完整文档：[docs/nexus/](docs/nexus/README.md)

---

## 补丁体系

`paper-server/`、`folia-server/`、`paper-api/` 都是 paperweight 生成的独立 git 仓库并被 `.gitignore` 忽略，
改动必须导出成补丁才能进入版本控制：

| 位置 | 内容 |
| --- | --- |
| `lmili-server/minecraft-patches/merged-v3/` | 32 个合并补丁 |
| `lmili-server/minecraft-patches/sources/` | 5 个 file patch |
| `lmili-server/paper-patches/merged-v3/` | 顶层 7 个 + `features/` 6 个 |
| `lmili-server/folia-patches/` | 当前为空 |
| `lmili-api/paper-patches/` | `merged-v3/` 4 个参与构建，`features-original/` 11 个仅存档 |

**流程**：改生成树代码 → 在对应子仓库 `git commit` → `./gradlew :lmili-server:rebuildPaperServerFeaturePatches`
（Minecraft 侧 `rebuildMinecraftFeaturePatches`，全量 `rebuildAllServerPatches`）→ 提交生成的 `.patch`。
自有改动用 `// Mili start` / `// Mili end` 包裹。详见 [补丁维护指南](docs/PATCH_MAINTENANCE_GUIDE.md)。

---

## 目录结构

```
LMili/
├── lmili-api/            # 插件编译期 API（含 paper-api/folia-api 生成的源码面），发布到 Central
├── lmili-server/         # 服务端核心
│   ├── src/main/java/fun/bm/mili/          # 核心实现（调度、身份、配置、命令、nexus…）
│   ├── src/minecraft/java/                 # NMS 覆盖层（paperweight 生成、不入库，由 minecraft-patches/ 重建）
│   └── minecraft-patches|paper-patches|folia-patches/
├── lmili-api-dev/        # API 开发示例（example/LMiliTestPlugin 为独立 Gradle 子项目）
├── nexus-client/         # Fabric 26.2 客户端 Mod（刻意不并入根 settings）
├── docs/                 # 项目文档
├── scripts/              # 补丁合并、结构检查、CI 环境脚本
├── paper-server/ folia-server/ paper-api/   # paperweight 生成，gitignored
└── gradle.properties     # 版本、mcVersion、foliaRef、weightVersion、clipVersion
```

---

## 兼容性边界（请如实告知用户）

- `chunk-parallel-mode = parallel` 时，region 内不同 chunk 的 tick 时序与 Folia 原版**不再严格一致**；
  依赖跨 chunk 时序的玩法（典型：跨 chunk 红石同步）可能偏差，技术/红石服应改用 `serial`。
- 公共调度器在 `RegionizedServer.init()`（POSTWORLD 插件启用前）才注册；早于该点的 `Mili.scheduler()`
  拿到 Noop。插件不要使用 `load: STARTUP`。
- 移除了 Folia 的 `folia-supported` 标记检查，准入门槛改由 `lmili.json` 承担。
- 两档 `chunk-parallel-mode` 是服务器级取舍，不是 bug 修复开关。

---

## 文档

| 文档 | 内容 |
| --- | --- |
| [项目介绍](docs/LMili项目介绍.md) | 定位、模块职责、版本与构建坐标 |
| [架构速查 WIKI](docs/WIKI.md) | 五张卡片架构、启动顺序时间线、常见坑 |
| [核心插件开发指南](docs/LMili核心插件开发指南.md) | 从零写一个 LMili 原生插件 |
| [统一调度 API 参考](docs/UNIFIED_SCHEDULER_API.md) | 签名、约束、Threading 系列、兼容桥 |
| [插件身份系统](docs/Plugin-Identity-System-zh.md) | 状态机、校验、冲突、`/pluginid` |
| [配置格式说明](docs/CONFIG_FORMAT.md) | TOML、约束注解与自愈行为 |
| [补丁维护指南](docs/PATCH_MAINTENANCE_GUIDE.md) | 导出流程与上游升级步骤 |
| [项目定位与现状](docs/PROJECT_SUMMARY_AND_POSITIONING.md) | 已接通项与已知缺口 |
| [Nexus 文档](docs/nexus/README.md) | 通道协议与各子系统 |
| [CHANGELOG](CHANGELOG.md) | 变更记录 |

---

## 许可与归属

核心代码沿用上游许可：GPL-3.0（继承 Folia/Paper，见 [licenses/GPL.md](licenses/GPL.md)），
贡献者可选用 MIT（[licenses/MIT.md](licenses/MIT.md)）。发布到 Maven Central 的 `lmili-api` POM 声明为
LGPL-3.0——使用该模块的插件按 LGPL 条款对待即可。上游作者与社区（PaperMC、Folia、Leaves、Luminol）
的贡献属于各自项目，本仓库的改动以 `// Mili start/end` 标记区分。
