# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### 插件身份系统（新增）

- **`lmili.json` 成为硬性准入门槛**：没有该文件的插件在启用时会被强制禁用；`schedulerDelegation` 唯一合法值为 `LMILI_REQUIRED`，声明为其他值同样拒绝加载。历史上"回退到 plugin.yml / BUKKIT_ONLY"的宽松路径已移除。
- **PluginId**：双段 `publisher.plugin` 形式，插件元数据中必须显式声明，不再是 Bukkit 插件名的别名。
- **两套状态机**：`PluginStatus`（DISCOVERED → LOADING → ACTIVE，以及 OBSERVE / CONFLICT / DISABLED / FAILED / UNLOADED）与 `LifecycleState`；调度准入只看 `canSchedule()`（ACTIVE 或 OBSERVE）。
- **运行时上下文**：`PluginRuntimeContext` 由身份派生出 `SchedulerDomain`、`ResourceQuota`、`PermissionContext`、`ObservabilityContext`。注册顺序修正为先把身份推进到 `ACTIVE` 再建上下文，避免 `onEnable` 期间提交任务被 `requireScheduleSlot` 误拒。
- **热重载**：同一 PluginId 再次启用时先 `PluginSchedulerBridge.unloadPlugin()` 清理旧运行时，再重建上下文；禁用时丢弃待注册命令并释放资源包线程通道。
- **`/pluginid`（别名 `/pld`）**：`list` / `info` / `conflicts` / `observe` / `enable` / `disable` / `tasks` / `status`，展示状态以 Bukkit 实际启用情况校正 registry 快照。
- **`resourcePack: true`** 的插件获得专用线程通道，也是 LMili 派发服务端资源包事件的落点。

### Nexus（服务端—客户端协同通道，新增）

- 可选的双向通道：协议 `2.2`，频道 `lmili:nexus`，服务端入口 `Nexus.get()` / `NexusApi`。
- 七个服务：`compute`、`chunk`、`media`、`event`、`notify`、`resourcepack`、`passthrough`。
- 默认拒绝、能力位双向声明，客户端侧由 Fabric 26.2 Mod（`nexus-client/`）实现；文档见 `docs/nexus/`。

### 统一调度运行时

- 区域内 chunk / 实体 / 自然生成 tick 恒并行，没有模式开关（旧 `chunk-parallel-mode` 等配置项已删除，残留键自动忽略）。契约见 `docs/FIDELITY_MATRIX.md`。
- `UnifiedRuntime` 正式接入主链：`UnifiedRuntimeHolder` 装配点与 `RegionSliceTask`（状态机 + 终态回调）；platform 模式切片经 `UnifiedRuntime.submit()` 走 work-stealing worker 池。
- 自适应切片：`calculateSlicePlan` / `recordSliceExecution` 形成 EWMA 学习闭环，region 销毁时同步清理预测器。
- P4 指标链接通：`RuntimeMetrics` 喂入 region tick 计时，经 `RuntimeMetricsAdapter` 暴露 worker 利用率/窃取统计；控制面面板接入。
- 长尾 Tick 诊断：`LongTailTickDiagnostics`（soft=50ms / hard=250ms），慢 tick 事件结构化可查。

### 跨区邮箱 / 冲突检测 / 实体依赖图

- **跨区邮箱**：`RegionMailboxManager`、`RegionMailbox`、`CrossRegionMessage` 接入真实溢出点（总队列满、目标 region 队列满），目标 region owner 线程在 tick 边界补投递，同一事件最多补投 2 次，容量上限 1024。
- **冲突检测**：`ConflictDetectorHolder` 喂入迟到完成/失败与 platform tick 超时信号，被动记录、零行为影响。
- **实体依赖图**：region 内实体按载具→乘客链拓扑排序后 tick（`entity-dependency-order`，默认开）；Kahn 环兜底回填不丢实体。
- **Phase 引擎**：`EntitySimulator.dependenciesSatisfied` 从恒真占位改为真实依赖门控。

### Tick barrier 正确性

- 修复 `RegionTickWorker` / `ChunkTickDispatcher` 的 **double-arrive**：`catch(failSlice)` 后 `finally` 再 `arriveSlice` 会让同一 generation 登记两次，barrier 提前放行导致下一 tick 与上一轮并发写 chunk。
- region 内并行丢弃 slice 时登记 barrier 到达；worker 关闭时 drain 残留 slice，`submit` 增加关闭守卫。
- 新增计数 `slicesDropped` / `slicesAbandoned`。

### 空世界剥离（Empty World Stripper）

- **问题背景**：多世界插件（典型：Multiverse）下玩家用传送门或 `/mv` 离开 A 世界后，A 世界里残留的实体、区块和方块实体仍每刻参与全局 tick，把整体 TPS 拖垮。
- **判据是「整个世界零玩家」**，不是单个 region：只有 `ServerLevel.players()` 完全为空才可能剥离；任何时刻有玩家立刻恢复完整 tick，避免误伤玩家所在的世界。
- **两种模式**（`experiment.empty_world_stripper.mode`）：`skip` 完全跳过该世界的动态 tick；`throttle` 按 `throttle-interval-ticks` 周期性放行一次完整 tick，兼顾远处世界的慢速演化。
- **宽限期**：最后一次有玩家的时刻起 `grace-period-seconds` 内不剥离，防止玩家在两个世界之间来回传送时反复切换造成抖动。
- **三处 tick 门控**：在 `ServerLevel.mili$tickRegion`（并行调度路径）与 `ServerLevel#tick` 的串行兜底路径中分别门控区块随机 tick、实体 tick（含 `ActivationRange`）、方块实体 tick，保证 dispatcher 未就绪时剥离依然生效；Kaiiju 实体节流的 `start/finish` 成对跳过，避免用过期计数推进节流窗口。时间/天气/world border/raids/计划刻等世界维护逻辑保持原样，不因剥离而跳变。
- **默认关闭**：`experiment.empty_world_stripper.enabled = false`，开启需显式配置；配置路径与说明由既有配置系统自动发现并写入 `lmili_config.toml`。
- **可观测**：`/mili perf` 在开启时额外输出 `empty_world_stripper` 面板，含被剥离世界名单与累计跳过的三类 tick 次数；`RegionTickDispatcher.getStats()` 同步暴露。

### 调度器 API

- `scheduleDelayed`（region 区域调度）延迟到期后才提交任务，返回两阶段取消句柄 `DelayedRegionSubmission`。
- `PluginSchedulerImpl.schedule(Callable, delay, unit)` 走真实延迟路径（此前 delay 被忽略、立即执行）。
- 周期任务 `active` 计数改为 per-handle 释放（此前实例字段共享，仅第一次 cancel 生效）。
- `VirtualThreadPool` 新增 `schedule(Callable, delay, unit)` 与 `isShutdown()`。

### 兼容桥

- `BukkitSchedulerBridge` 接管 Folia 下抛 `UnsupportedOperationException` 的 `CraftScheduler.handle`：同步调用转交全局 tick 线程，异步调用转交 worker。
- 公共调度器在 `DedicatedServer` 加载任何插件之前经 `RegionizedServer.init()` 注册（幂等，`initPostWorld` 二次调用短路）；`load: STARTUP` 与 `load: POSTWORLD` 插件在 `onEnable` 里都能直接用 `Mili.scheduler()` 提交任务。仅非标准启动路径下未注册时才退回 no-op。

### 村民优化

- 修复补货单位错误：配置为毫秒却按游戏刻比较（默认 540000 被当作 7.5 小时）。
- 间隔计时改用单调 `getGameTime()`（新增 PDC 键 `mili_last_restock_tick`），不再受 `/time set`、睡眠跳时影响。

### 配置系统

- `@ConfigInfo` 新增 `range()` 与 `choices()`：越界或不在候选集合内的值在加载期被改回默认值并记一条诊断。
- 首次启动导出 `lmili_global_config.example.toml`，按模块列出全部键、默认值与中文说明，仅在文件不存在时生成。
- 不支持热重载的字段以 `@HotReloadUnsupported` 标注：热重载只改磁盘文件，运行值维持到下次重启。
- 修复 `beforeFinalLoad` 按字段数重复注册的问题，改为模块级注册一次。
- 修复 `/bar <tps|memory|region> toggle` 非 UUID 输入的未捕获异常与重复提示。

### 文档

- README（中/英）、`docs/` 核心对外文档、`SKILL.md`、`CODEBUDDY.md` 整批重写，以当前代码为唯一依据：模块名、Gradle 任务名、补丁数量、调度 API、身份门槛、命令字面量（含 `/lmiliconfig`）均与代码对齐。
- 补丁数量以实测为准：Minecraft 侧 `minecraft-patches/merged-v3/` 32 个 + `sources/` 5 个 file patch，Paper 侧 `paper-patches/merged-v3/` 顶层 7 个 + `features/` 6 个，Folia 侧为空。
- 新增 `docs/FIDELITY_MATRIX.md`（保真契约矩阵）、`docs/BENCHMARK_METHODOLOGY.md`（基准测试方法论），以及 `docs/UNIFIED_SCHEDULER_API.md`、`docs/Plugin-Identity-System-zh.md`、`docs/PATCH_MAINTENANCE_GUIDE.md`、`docs/PROJECT_SUMMARY_AND_POSITIONING.md`、`docs/WIKI.md`。

### 实体 tick 滚动预算削峰（多实体集中区域）

- **根因**：实体高度集中在同一 region 时，`mili$tickRegion` 在该 region 线程上串行全量 tick，耗时随实体数线性上涨，而全局 tick 要等最慢 region —— mspt 峰值直接等于该 region 的实体 tick 总时长；即便打开旧的时间/shard 预算，也是「超出即丢弃剩余」且无续跑位置，下一 tick 从队首重来，队尾实体被反复跳过，tick 行为不稳定。
- **Layer 0 滚动预算 + 跨 tick 轮转**：新增 `RolloutWindow`（锚点定位）与 per-region 状态，每 region 每 tick 只消耗 `entity_tick_performance.entity-tick-smooth-budget-ms`（默认 20ms）；超出的实体不丢弃，记锚点顺延到后续 tick 补齐，走完一整圈后清空锚点回到普通路径。锚点按实体 id 定位而非数组下标，实体增删导致顺序漂移时自动回卷，不会错位或卡死。
- **默认启用、轻载零影响**：`entity-tick-smooth-enabled` 默认 `true`；region 实体数低于 `entity-tick-smooth-min-entities`（默认 128）时完全不进入该路径，行为与原版一致。与按距离优先级排序协同时（近→远数组），近处实体天然先被 tick。
- **指标**：`deferred_entities` / `rollout_ticks` / `max_ticking_entities` 并入每 region 实体指标快照。
- **热路径**：单实体计时改为按需开启（metrics 关闭且慢实体阈值置 0 时不再付出每实体两次 `System.nanoTime()`）。
- **验证**：新增 `RolloutWindowTest`（锚点续跑 / 末尾回卷 / 失效回退 / 单实体退化推进）；并把 `lmili-server/src/test/java` 纳入 test sourceSet —— 该模块 40 个既有测试此前从未进入 CI 编译执行。

### 内置 spark（打开服务端即用）

- **背景**：上游/Maven 的 spark 无法在 LMili 上运行（Folia 强制禁用了服务端内置 spark），因此把 lucko/spark 的 `spark-api` / `spark-common` / `spark-lmili` 三个模块**源码并入本仓库** `lmili-spark/`（自包含构建脚本，版本统一走 `gradle.properties` 的 `sparkVersion`），CI 无需任何外部检出即可构建出带 spark 的产物。
- **依赖固化**：两个上游 SNAPSHOT 依赖（`bytesocks-java-client`、`adventure-text-feature-pagination`）以 jar 形式存于 `lmili-spark/spark-common/local-repo/`（changing 模块入库保证可复现构建），`bytesocks` 的传递依赖 `Java-WebSocket:1.6.0` 显式声明。
- **嵌入**：`lmili-server` 构建时把 `:lmili-spark:spark-lmili` 的 `shadowJar` 产物嵌入服务端 jar 的 `builtin-plugins/`。
- **释放（paper-server 补丁）**：新增 feature 补丁 `0002-lmili-spark-lmili.patch` —— 在 `org.bukkit.craftbukkit.Main#main` 入口反射调用 `BundledPluginInstaller.installToPlugins(args)`，在 Folia 扫描插件目录之前把内置 jar 释放到 `plugins/spark-lmili.jar`，随后走标准插件管线加载启用；支持 `-P/--plugins` 自定义目录、CRC32 幂等与「服主自备 spark 则让位」。反射调用避免 paper-server 编译期依赖 lmili-server，失败不阻断启动。
- **验证**：全新空目录启动自动得到 `plugins/spark-lmili.jar` 并注册 `id=lucko.spark status=ACTIVE`、`spark v1.10.197 enabled on LMili`；重启幂等（文件 mtime 不变）、无重复插件告警、0 ERROR。

### 启动告警修复 + 观测捕获延迟注册

- **NPE 修复**：核心路径下 `MiliOptimizations.init()` 在 POSTWORLD 阶段执行，宿主插件解析必然为 null，此前每次启动都会经 `PaperEventManager.registerEvents` 对 null owner 解引用抛一条 NPE WARN 堆栈。
- **延迟注册（让捕获真正生效）**：`AutoSchedulerCapture` 在无宿主时不再放弃，改为武装自重排探针 —— 走 LMili 自有调度 `Mili.scheduler().runDelayed`，按 5s/10s/20s/40s 退避探测「任意已启用插件」，命中后立即完成 Bukkit listener + 采样任务注册；尝试上限 4 次，避免无插件长跑服务器持续消耗匿名提交额度。不新建线程、不用 Bukkit `runTaskTimer`。
- **验证**：实机启动确认 `[AutoSchedulerCapture] listening (sampling every 5s), host=Catalyst`，NPE 堆栈消失、无调度器限制告警；新增无宿主注册 / 未注册注销的回归测试。

## [26.2-R0.1] - 2026-08-20

### 第一个正式版本发布 🎉

LMili 是基于 Paper → Folia fork 链的 Minecraft 26.2 服务端核心，专注于在 Folia 区域多线程调度模型之上提供稳定性修复、bug 修复、通用性能优化以及更多 API。

### 核心架构

- **RegionTickPool 调度增强**：将 Folia "每区域独占一线程" 的模型替换为共享 worker 池 + 优先级调度，显著减少大量空闲 region 时的 CPU 占用
  - Virtual Thread 后端：基于 JDK 25 虚拟线程，以同步风格编写异步逻辑
  - DAG 并行调度：非阻塞回调驱动，稀疏冲突图替代 O(n²) 矩阵
  - Work-Stealing 负载均衡：全局工作窃取，自动平衡各 region 负载
  - 阻塞操作隔离：专用平台线程池 + 信号量限流，防止 carrier pinning
  - 对象池复用：ThreadLocal 池实现热路径零分配
  - 渐进式迁移：通过桥接器灰度切换新旧调度路径

### Folia 稳定性修复

- **Region Balancer**：共享线程池 + 优先级队列替代 Folia 每区域独占线程，动态负载均衡
- **Region Load Monitor**：无锁滑动窗口统计区域 tick 耗时
- **Adaptive TPS Manager**：根据实时负载动态调整 TPS
- **Cross-Region Helper**：类型化跨区事件队列（实体伤害、方块通知等）
- **RegionTaskIdRegistry**：全局 UUID 注册中心，防止跨区块任务 ID 碰撞导致崩溃
- **全局实体计数器**：按区域聚合 mob 数量，避免 O(entities) 扫描
- **线程安全加固**：全局 `catch(Exception)` → `catch(Throwable)`，防止 OOM/StackOverflow 等 Error 导致调度器线程静默死亡

### Bug 修复

- 玩家重生位置修正
- 实体传送（跨区/末影珍珠/维度切换）一系列竞态修复
- 区域外寻路/拴绳/目标选择防护
- POI 更新延迟、区块重载检测、龙部件同步等修复
- RegionizedTaskQueue 并发引用修正
- RegionizedWorldData 空连接 NPE 修复
- 已移除实体仍添加效果问题修复
- /save-all 区域安全化

### 通用性能优化

来自 Gale / Lithium / Pufferfish / SparklyPaper / Kaiiju / Petal / Krypton / Leaves 等上游的通用优化：

- 噪声生成、AI 属性集合、大脑映射、准则映射等数据结构优化
- 实体移动零位移跳过、可变实体唤醒时长、canSee 检查优化
- 区块加载查找削减、投射物区块加载削减、寻路区域限制
- 网络与协议层优化、区块增量压缩
- 村民 lobotomize（发呆）优化、传感器工作削减
- 异步寻路、动态视距、实体数据脏追踪、CPU 亲和性、SIMD 优化

### API 扩展

- **Mili 调度器 API**：挂起式调度器（Mili、Scheduler、EntityScheduler、EntityTaskContext），支持 awaitCrossRegion 跨区挂起
- **Tick Regions API**：查询/操作 tick 区域的 API（ThreadedRegionizer、ThreadedRegion、TickRegionData、RegionStats）
- **ReplayMod 摄影师**：创建 ReplayMod 摄影师实体进行录像
- **Bytebuf API**：面向插件的自定义数据包读写 API
- **数据包事件**：PacketInEvent / PacketOutEvent 监听数据包收发
- **实体传送异步事件**：EntityTeleportAsyncEvent、PreEntityPortalEvent、PostEntityPortalEvent
- **传送门事件**：PortalLocateEvent、EndPlatformCreateEvent
- **玩家事件**：PostPlayerRespawnEvent、PlayerOperationLimitEvent
- **Waypoint API**：实体路径点追踪与恢复 API

### 配置系统

- TOML 配置文件（纯 Java night-config 解析实现）
- 配置模块按类别分组（function / experiment / optimizations / fixes / misc / region_tick_pool 等）；每个模块注册自己的 `<模块名>config` 命令（主配置即 `/lmiliconfig`）

### Maven 发布

API 坐标：`io.github.xucy10:lmili-api`

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    compileOnly("io.github.xucy10:lmili-api")
}
```

### 环境要求

- JDK 25+
- Git 2.x（Windows 需启用长路径支持）

### 构建

```bash
git clone https://github.com/MiliMCL/LMili.git
cd LMili
./gradlew applyAllPatches --no-configuration-cache --no-build-cache
./gradlew :lmili-server:createPaperclipJar
```

[26.2-R0.1]: https://github.com/MiliMCL/LMili/releases/tag/26.2-R0.1
