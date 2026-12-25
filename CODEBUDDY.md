# CODEBUDDY.md

This file provides guidance to CodeBuddy / AI code assistants when working with code in this repository.

## 项目概述

**LMili**（仓库 MiliMCL/LMili，分支 `ver/26.3`）是基于 [Folia](https://github.com/PaperMC/Folia) 的 Minecraft 26.3 服务端核心，使用纯 Java 25 构建。上游链为 Minecraft → Paper → Folia → Luminol(rebrand) → LMili，在 Folia 区域多线程模型之上做稳定性修复、通用性能优化与自有 API（统一调度、插件身份、Nexus）。

- **版本**：`26.3-R0.2`（`gradle.properties`），`mcVersion=26.3`
- **包名**：`fun.bm.mili`；自有 API 子包 `fun.bm.mili.lmili`
- **构建**：Gradle Kotlin DSL + Hyacinthusweight 补丁系统（`paperweightVersion=2.0.3-SNAPSHOT`）+ Hyacinthusclip/Riceear（`clipVersion=3.0.20`）
- **上游基线**：`foliaRef=78a3f6279967dbc6dc26f7683e29ab7c35106861`
- **许可证**：核心 GPL-3.0；`lmili-api` 发布 POM 为 LGPL-3.0

> `paper-server/`、`folia-server/`、`paper-api/` 是 paperweight 生成的独立 git 仓库，已被 `.gitignore` 忽略，不要直接改。

---

## 常用命令

任务前缀一律是 `:lmili-server:`（不是 `:mili-server:`）。

```bash
# 首次构建（必须）
./gradlew applyAllPatches --no-configuration-cache --no-build-cache

# 编译验证
./gradlew :lmili-server:compileJava

# 单元测试
./gradlew :lmili-server:test

# 构建 Paperclip JAR
./gradlew :lmili-server:createPaperclipJar

# 本地启动验收
./gradlew :lmili-server:runPaperclip
```

低配机器建议追加 `--no-daemon --max-workers=1` 并限制堆（`-Xmx768m~1400m`）。注意 `:lmili-server:compileTestJava` 存在与当前改动无关的既有失败项，不要用它的结果判断改动是否正确。

### 补丁导出

```bash
./gradlew :lmili-server:rebuildPaperServerFeaturePatches
./gradlew :lmili-server:rebuildMinecraftFeaturePatches
./gradlew :lmili-server:rebuildAllServerPatches
```

根项目没有 `rebuildPatches` 任务。流程：改生成树 → 子仓库 commit → 上述任务重导 → 提交 `.patch`。

---

## 模块结构

```
LMili/
├── lmili-api/        # 插件编译期 API（含 paper-api/folia-api 生成的源码面），发布到 Central
├── lmili-server/     # 服务端核心
│   ├── src/main/java/fun/bm/mili/          # 核心实现
│   ├── src/minecraft/java/                 # NMS 覆盖层（paperweight 生成、不入库，由 minecraft-patches/ 重建）
│   └── minecraft-patches|paper-patches|folia-patches/
├── lmili-api-dev/    # API 开发示例（example/LMiliTestPlugin 为独立 Gradle 子项目）
├── nexus-client/     # Fabric 26.2 客户端 Mod（刻意不并入根 settings）
├── docs/             # 项目文档
├── scripts/          # 补丁合并、结构检查、CI 环境脚本
└── paper-server/ folia-server/ paper-api/   # paperweight 生成，gitignored
```

### Java 包结构（`lmili-server/src/main/java/fun/bm/mili`）

| 包 | 说明 |
|---|------|
| `api` | 对服务端内部的镜像/桥接入口 |
| `bridge` | 区块—区域桥接（ChunkRegionBridge） |
| `chunk` | 区块生命周期、异步处理、热度追踪、视距优化 |
| `command` | 命令系统（`/bar`、`/control`、`/pluginid`、`/lmiliconfig` 等，RootNode 注册到 dispatcher 根） |
| `config` | 配置模块与 TOML 加载（`ConfigInfo`、`ConfigsInstance`） |
| `identity` | 插件身份系统接线（`PluginIdentityBootstrap`、`PluginIdCommand`） |
| `metrics` | bStats 统计 |
| `nexus` | Nexus 服务端通道实现 |
| `portal` | 传送门管理 |
| `utils` | 区域调度、网络优化、内存管理、村民、并发数据结构等 |
| `villager` | 村民优化器 |
| `lmili` | 自有 API 子包：`api` / `coordinator` / `thread` / `runtime` / `observability` / `i18n` / `commands` 等 |

### 继承链

```
Minecraft（原版）
  └── Paper（服务端框架）
        └── Folia（区域多线程调度）
              └── LMili（本项目）
```

---

## 关键概念速记

- **统一调度**：权威入口 `Mili.scheduler()` / `UnifiedSchedulerAPI` / `Threading`。插件不得自建线程（`new Thread`、`Executors`、`supplyAsync`、`Thread.sleep`）。两个同名 `PluginScheduler` 语义不同：`fun.bm.mili.api.PluginScheduler` 面向 region/位置调度，`lmili.api.threading.PluginScheduler` 面向延迟/周期。挂起式 API 会抛受检异常 `EntityOrphanedException`。
- **插件身份**：`lmili.json` 是硬门槛，`schedulerDelegation` 唯一合法值 `LMILI_REQUIRED`。身份必须先推进到 `ACTIVE` 再建 runtime context，否则 `onEnable` 期间调度被 `requireScheduleSlot` 误拒。
- **配置**：TOML（`lmili_config.toml`），字段用 `@ConfigInfo(range/choices/comments)` 声明约束，`@HotReloadUnsupported` 标记不可热重载字段；首次启动导出 `lmili_global_config.example.toml`。键路径含分类前缀（如 `experiment.region_tick_pool.*`）。
- **Nexus**：可选服务端↔客户端通道，协议 2.2，频道 `lmili:nexus`，七个服务（compute/chunk/media/event/notify/resourcepack/passthrough）。
- **兼容桥**：`BukkitSchedulerBridge` 接管 Folia 下抛 `UnsupportedOperationException` 的 `CraftScheduler.handle`；公共调度器在 `DedicatedServer` 加载任何插件之前经 `RegionizedServer.init()` 注册（幂等）；STARTUP/POSTWORLD 插件 `onEnable` 里可直接提交任务，仅非标准启动路径未注册时退回 no-op。

---

## 关键配置文件

| 文件 | 说明 |
|------|------|
| `gradle.properties` | 版本 `26.3-R0.2`、`mcVersion=26.3`、`foliaRef=78a3f62…`、`paperweightVersion=2.0.3-SNAPSHOT`、`clipVersion=3.0.20` |
| `settings.gradle.kts` | 根项目名 `mili`，含 `lmili-api`、`lmili-server`、`lmili-api-dev/example/LMiliTestPlugin` |
| `lmili-server/build.gradle.kts` | paperweight fork 链、hyacinthusclip、paperclip 构建 |
| `lmili_config.toml` | 运行时主配置（TOML） |

---

## 补丁分布（实测）

| 目录 | 数量 |
|------|------|
| `lmili-server/minecraft-patches/merged-v3/` | 32 个合并补丁 |
| `lmili-server/minecraft-patches/sources/` | 5 个 file patch |
| `lmili-server/paper-patches/merged-v3/` | 顶层 7 个 + `features/` 6 个 |
| `lmili-server/folia-patches/` | 空 |
| `lmili-api/paper-patches/` | `merged-v3/` 4 个参与构建，`features-original/` 11 个仅存档 |

---

## 修复标记约定

所有对生成树的改动使用 `// Mili start` / `// Mili end`（或 `// Mili start - fix:`）注释包裹，便于补丁审计与合并。

---

## 环境要求

| 依赖 | 版本 | 说明 |
|------|------|------|
| JDK | 25+ | 构建工具链；本机便携 JDK 位于 `~/.gradle/jdks/temurin-25/jdk-25.0.5.1+2` |
| Git | 2.x | Windows 需启用长路径支持 |

构建时建议分配 ≥ 4GB 内存；低配机器请限制堆并关闭 daemon/并行。

---

## 包名映射

| 旧包名（已弃用） | 新包名 |
|-----------------|--------|
| `me.earthme.luminol` | `fun.bm.mili.lmili` |
| `me.earthme.luminol.api` | `fun.bm.mili.lmili.api` |

注意：`lmili-server/src/main/java/` 下的核心实现使用 `fun.bm.mili.*`（部分进入 `fun.bm.mili.lmili.*` 子包），而 `lmili-api/` 提供 `fun.bm.mili.api` 与 `fun.bm.mili.lmili.api` 两套对外 API 面。
