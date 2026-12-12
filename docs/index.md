---
layout: home

hero:
  name: LMili（米粒）
  text: 基于 Folia 区域线程模型的 Minecraft 26.2 服务端核心
  tagline: 统一的调度权威、可核验的插件身份、可观测可干预的运行时。让区域线程模型重新变得可写、可观测、可干预。
  image:
    src: https://raw.githubusercontent.com/MiliMCL/LMili/ver/26.2/public/image/Mili/mili-logo.png
    alt: LMili
  actions:
    - theme: brand
      text: 快速开始
      link: /guide/getting-started
    - theme: alt
      text: 插件开发指南
      link: /LMili核心插件开发指南
    - theme: alt
      text: GitHub
      link: https://github.com/MiliMCL/LMili

features:
  - title: 统一调度权威
    details: 所有插件任务只能经 Mili.scheduler() / UnifiedSchedulerAPI 提交。同步任务落在全局 tick 线程，异步任务走统一 worker，位置与实体任务路由进对应 region。不存在第二套调度器。
    link: /UNIFIED_SCHEDULER_API
    linkText: 调度 API 参考
  - title: 插件身份系统
    details: JAR 根目录必须提供 lmili.json，声明规范 ID、类型与调度委托。没有它的插件会被强制禁用并打印原因；身份注册后才有调度域、资源配额与权限上下文。
    link: /Plugin-Identity-System-zh
    linkText: 身份系统说明
  - title: Bukkit 兼容桥
    details: 既有插件的 Bukkit.getScheduler().runTask* 并不失效：同步系列转投全局 tick 线程、异步系列转统一 worker，并补上句柄与随插件卸载清理的能力。兼容路径，不是推荐写法。
    link: /guide/core-concepts
    linkText: 核心概念
  - title: 中央协调器
    details: TPS 采样、IO 反馈环、自适应切片、策略广播按依赖拓扑序装配，经 /control 暴露给运维，插件侧通过 Coordinator 接口受限访问。
    link: /CENTRAL_COORDINATOR
    linkText: 协调器设计
  - title: 两种产品身份
    details: chunk-parallel-mode 一个开关切换定位——serial 是更省线程的 Folia（region 内 tick 语义与原版一致），parallel（默认）是 region 内 chunk 并行 tick 的新服务端。
    link: /FIDELITY_MATRIX
    linkText: 保真契约矩阵
  - title: Nexus 协同通道
    details: 可选的服务端—客户端通道（频道 lmili:nexus，协议 2.2），默认拒绝、能力位双向声明，插件侧入口是 Nexus.get() / NexusApi。
    link: /nexus/
    linkText: Nexus 文档
---

## 上游链与坐标

上游链：Minecraft → Paper → Folia → **LMili**。包名 `fun.bm.mili`，仓库
[MiliMCL/LMili](https://github.com/MiliMCL/LMili)（分支 `ver/26.2`），插件 API 坐标
`io.github.xucy10:lmili-api`，需要 **JDK 25+**。

::: warning 先说清的边界
- 插件 JAR 根目录没有 `lmili.json`（或必填字段不全、ID 不合法），会在 enable 阶段被**强制禁用**——这是准入门槛，不是可选标记。
- Maven Central 上已发布的 `lmili-api` 版本可能滞后于仓库代码：中央的 `26.2-R0.1`（2026-08-14）早于 `CancellableTask` 与 `UnifiedSchedulerAPI` 的引入，引用它们会 `NoClassDefFoundError`。引入前请先核对中央实际版本，解析不到或缺类时改用本地 `:lmili-api` 产物。详见[核心插件开发指南](/LMili核心插件开发指南)。
- `chunk-parallel-mode = parallel` 时 region 内不同 chunk 的 tick 时序与 Folia 原版不再严格一致，技术 / 红石服应改用 `serial`。
:::
