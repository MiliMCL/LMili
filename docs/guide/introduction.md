# 简介

LMili（米粒）是基于 Folia 区域线程模型的 **Minecraft 26.2 服务端核心**，包名
`fun.bm.mili`，仓库 [MiliMCL/LMili](https://github.com/MiliMCL/LMili)（分支
`ver/26.2`），需要 JDK 25+。上游链：Minecraft → Paper → Folia → LMili。

## 它解决什么问题

Folia 把世界 tick 拆成区域并行，却同时抽空了「主线程」这个概念：`CraftScheduler`
直接抛 `UnsupportedOperationException`，插件既有的 `runTask*` 写法全部失效；官方的
region/Entity 调度是双回调风格，写起来容易漏掉实体已消失的分支。更关键的是，一旦
允许插件自建线程池或绕过调度器，服务端的任务总量、配额和归属就都无从谈起。

LMili 的应对是四层，层层收敛到同一个目标：**让区域线程模型重新变得可写、可观测、可干预。**

| 层级 | 做什么 |
| --- | --- |
| **统一调度权威** | 所有插件任务只能经 `Mili.scheduler()` / `UnifiedSchedulerAPI` 提交。同步任务落在全局 tick 线程（唯一的全局串行点），异步任务走统一 worker，位置/实体任务路由进对应 region。不存在第二套调度器。 |
| **插件身份系统** | JAR 根目录必须提供 `lmili.json`，声明规范 ID、类型与调度委托。没有它的插件会被**强制禁用**并打印原因；身份注册后才有调度域、资源配额与权限上下文。 |
| **Bukkit 兼容桥** | 既有插件的 `Bukkit.getScheduler().runTask*` 并不失效：同步系列转投全局 tick 线程、异步系列转统一 worker，并补上句柄与随插件卸载清理的能力。兼容路径，不是推荐写法。 |
| **中央协调器** | TPS 采样、IO 反馈环、自适应切片、策略广播按依赖拓扑序装配，经 `/control` 暴露给运维，插件侧通过 `Coordinator` 接口受限访问。 |

## 两种可切换的产品身份

由 `experiment.region_tick_pool.chunk-parallel-mode` 一个开关切换定位，行为契约见
[保真契约矩阵](/FIDELITY_MATRIX)，验证方法见[基准测试方法论](/BENCHMARK_METHODOLOGY)。

| 模式 | 身份 | 适合 |
| --- | --- | --- |
| `serial` | 更省线程的 Folia：region 内 tick 语义与原版一致 | 红石 / 技术服 / 重度依赖跨 chunk 时序的插件 |
| `parallel`（默认） | region 内 chunk 并行 tick 的新服务端 | 高密度主世界的大型生存服 |

## 与 Mili 的关系

LMili 与「Mili（生电分支）」是两条产品线。Mili 面向生电/红石玩法，带有 Carpet
兼容、红石、更新抑制等模块；LMili 不携带这些模块，取而代之的是统一调度权威、插件
身份系统、中央协调器与 Nexus 通道。两者共享包名历史与部分上游补丁，但配置项、准入
门槛和目标用户都不同。

## 兼容性边界（请如实告知用户）

- `chunk-parallel-mode = parallel` 时，region 内不同 chunk 的 tick 时序与 Folia 原版**不再严格一致**；依赖跨 chunk 时序的玩法（典型：跨 chunk 红石同步）可能偏差，技术/红石服应改用 `serial`。
- 公共调度器在 `RegionizedServer.init()`（POSTWORLD 插件启用前）才注册；早于该点的 `Mili.scheduler()` 拿到 Noop。插件不要使用 `load: STARTUP`。
- 移除了 Folia 的 `folia-supported` 标记检查，准入门槛改由 `lmili.json` 承担。
- 两档 `chunk-parallel-mode` 是服务器级取舍，不是 bug 修复开关。

## 下一步

- [快速开始](/guide/getting-started)：从源码构建并起服验收
- [核心概念](/guide/core-concepts)：区域线程、调度权威、插件身份
- [项目介绍](/LMili项目介绍)：定位、模块职责、版本与构建坐标
- [架构速查（WIKI）](/WIKI)：五张卡片架构、启动顺序时间线、常见坑
