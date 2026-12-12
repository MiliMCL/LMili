# LMili 项目介绍

> 本文只描述当前仓库（`ver/26.2` 分支，工作区现状）的事实。凡是代码与旧文档冲突的地方，一律以代码为准。

## 它是什么

LMili 是一个 Minecraft 26.2 服务端核心，包名 `fun.bm.mili`，仓库 [MiliMCL/LMili](https://github.com/MiliMCL/LMili)。
它从 PaperMC/Folia 分叉，经 Luminol 改名而来：`01-rebrand-consolidated.patch` 的头部仍保留
「Consolidated from 0001-Rebrand-to-Luminol.patch」字样，补丁内也还留着 `// Luminol - ...` 注释，
这是识别上游来源的可靠标记。继承链是 Minecraft → Paper → Folia → Luminol（rebrand）→ LMili。

它和「Mili（生电分支）」的关系需要说清楚：**这是两条产品线**。Mili 分支面向生电/红石玩法，带有
Carpet 兼容、红石、更新抑制等模块；LMili 不携带这些模块，取而代之的是统一调度权威、插件身份系统、
中央协调器与 Nexus 通道。两者共享包名历史与部分上游补丁，但配置项、准入门槛和目标用户都不同。
看到 `mili_carpet_config.toml`、`leaves-api/` 这类名词的文档，描述的都是别的工程或旧版本，
不要据此理解本仓库（`paper-api/`、`folia-api/` 是 paperweight 生成的真实目录，见下文「模块」）。

## 版本与构建坐标

| 项 | 值 | 出处 |
| --- | --- | --- |
| 项目版本 | `26.2-R0.1` | `gradle.properties` → `version` |
| group | `io.github.xucy10` | 同上 |
| Minecraft | 26.2 | `mcVersion=26.2` |
| Java toolchain | 25（`options.release = 25`） | 根 `build.gradle.kts` |
| paperweight fork | `hyacinthusweight` 2.0.15 | `weightVersion` |
| paperclip | `hyacinthusclip` 3.0.18 | `clipVersion` |
| Folia 基线 commit | `57f643f10e0a9d01024773232d38ae666067d593` | `foliaRef` |
| API 发布坐标 | `io.github.xucy10:lmili-api` | `lmili-api/build.gradle.kts` |

`settings.gradle.kts` 里 `rootProject.name = "mili"`，但子项目名是 `lmili-api` / `lmili-server`，
示例插件是 `:lmili-api-dev:example:LMiliTestPlugin`（projectDir 显式重定向）。写 Gradle 命令时用
`:lmili-server:*` / `:lmili-api:*`，不存在 `mili-server` 这种任务路径。

## 模块

**lmili-api** 是插件编译期 API，同时把 `paper-api/`、`folia-api/` 生成的源码面并入同一个 source set，
所以产物 jar 里既有 `fun/bm/mili/**`，也有完整的 `org/bukkit/**`、`io/papermc/**` 等 Paper/Folia API 面。
判别「完整版还是精简版 API」要看 `fun/bm/mili/api/` 下有没有 `UnifiedSchedulerAPI` 与 `CancellableTask`
（中央已发布的 `26.2-R0.1` 早于 `CancellableTask` 与 `UnifiedSchedulerAPI` 的引入，引用它们会 `NoClassDefFoundError`）。

它对外提供四组东西：

- `fun.bm.mili.api`：公共调度 API（`Mili`、`Scheduler`、`PluginScheduler`、`UnifiedSchedulerAPI`、`EntityScheduler`、`EntityTaskContext`、`CancellableTask`、`SyncTask*`、安全类）。
- `fun.bm.mili.lmili.api.identity`：插件身份模型与 `lmili.json` 加载器（`LmiliJsonLoader`、`PluginId`、`PluginIdentity`、状态机）。
- `fun.bm.mili.lmili.api.threading`：Threading 系列（`Threading`、`PluginScheduler`、`PluginExecutor`、`StructuredConcurrency`），面向延迟/周期任务。
- 其余：`world/`（按世界调度）、`coordinator/`（协调器契约）、`nexus/`（Nexus 门面）、`observability/`、`event/`、`portal/`、`entity/` 事件。

**lmili-server** 是服务端核心，`src/main/java/fun/bm/mili/` 下按职责分包：

| 包 | 职责 |
| --- | --- |
| `lmili/thread/scheduler` | 公共调度实现、Bukkit 兼容桥、调度架构与隔离 |
| `lmili/thread/regiontick` | 区域 tick 分发、DAG、切片、worker 池、预加载 |
| `lmili/thread/runtime` | 统一运行时（自适应切片、指标、长尾诊断） |
| `lmili/thread/command` | 指令注册派发 |
| `lmili/thread/resourcepack` | 插件专属资源包线程通道 |
| `identity` | 插件身份引导（接线 Bukkit 生命周期） |
| `config` + `config/modules` | TOML 配置系统与 80 个模块（七类） |
| `lmili/commands`、`command`、`lmili/command` | 命令树 |
| `coordinator` | 中央协调器组件 |
| `nexus` | Nexus 服务端实现 |
| `chunk`、`villager`、`portal`、`metrics`、`utils`、`bridge` | 玩法与基础设施优化 |

**lmili-api-dev/example/LMiliTestPlugin** 是可运行的示例插件，`plugin.yml` 与 `lmili.json` 都在，
适合作为接入模板。

**nexus-client/** 是独立的 Fabric 26.2 客户端 Mod 工程，刻意不并入根 `settings.gradle.kts`，
用 `./gradlew -p nexus-client build` 单独构建。

## 关键子系统（一句话版）

- **统一调度**：`RegionTickBootstrap.init()` 复用 `MiliSchedulerHolder` 的共享 scheduler，
  装配 UnifiedRuntime 后调用 `Mili.registerScheduler(new PublicSchedulerAdapter(...))`；
  该 init 由 `TickRegions.start()` 触发，并在 `MinecraftServer.initPostWorld()` 中提前到
  POSTWORLD 插件启用之前执行（见 `34-ensure-region-scheduler-before-postworld.patch`）。
- **身份门槛**：`PluginIdentityBootstrap` 监听 `PluginEnableEvent`（MONITOR），读 `lmili.json`；
  无文件 → 禁用插件；`schedulerDelegation != LMILI_REQUIRED` → 禁用插件。
- **兼容桥**：`BukkitSchedulerBridge` 接管 `CraftScheduler.handle`（Folia 下原本抛异常），
  同步任务投全局 tick 线程，异步任务走 LMili worker。
- **配置**：`ConfigManager.initConfigs()` 注册 `lmili_config`，字段级 `@ConfigInfo` 约束 +
  首次启动导出 `lmili_global_config.example.toml`。

## 补丁体系概览

补丁分四层，构建时按 fork 链应用：Folia（`folia-server`）→ LMili（`paper-server`）→ Paper API（`paper-api`）。
真实目录见 [PATCH_MAINTENANCE_GUIDE.md](PATCH_MAINTENANCE_GUIDE.md)，此处只强调三点事实：

1. `paper-server/`、`folia-server/`、`paper-api/` 是 paperweight 生成的独立 git 仓库且被 `.gitignore` 忽略，
   直接改它们不会进主仓库。
2. `minecraft-patches/features/`、`resources/` 为空；特征补丁都在 `minecraft-patches/merged-v3/`。
3. `lmili-server/paper-patches/` 下没有 `features/` 原始目录，只有 `merged-v3/`（顶层 7 个 + `features/` 6 个）。

## 许可证

核心 GPL-3.0（[licenses/GPL.md](https://github.com/MiliMCL/LMili/blob/ver/26.2/licenses/GPL.md)），贡献者可选用 MIT（[licenses/MIT.md](https://github.com/MiliMCL/LMili/blob/ver/26.2/licenses/MIT.md)）。
`lmili-api` 发布到 Maven Central 时 POM 声明 LGPL-3.0，与 README 徽章的口径不同——以各自文件的声明为准。
