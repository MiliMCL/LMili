# LMili 项目定位与现状总结

> 本文是「当前时点的项目快照」，用来回答三个问题：我们站在哪里、已经接通了什么、还差什么。
> 具体细节以各专题文档为准；数字均为实测（计数命令见文末）。

## 1. 定位

LMili 是面向 Minecraft 26.2 的**区域线程模型服务端核心**，目标用户是两类：
写新插件的人（需要统一调度、身份、观测），和运维既有插件生态的人（需要兼容与可干预）。

与上游的差异不是「多几个优化开关」，而是把 Folia 抽空的三件事补回来：

| 维度 | 上游 Folia/Paper | LMili |
| --- | --- | --- |
| 调度 | 双回调 region/Entity 调度 + 自建线程各自为政 | 唯一调度权威：`Mili.scheduler()` / `UnifiedSchedulerAPI` / `Threading` |
| 插件准入 | `folia-supported` 标记检查（已移除） | `lmili.json` 规范 ID + `LMILI_REQUIRED` 硬门槛 |
| 归属与配额 | 无 | 身份派生 SchedulerDomain / ResourceQuota / PermissionContext，`/pld status` 可见 |
| 兼容性 | `CraftScheduler` 直接抛异常 | Bukkit 兼容桥接管，同步→全局 tick 线程，异步→worker |
| 运行时 | 无统一控制面 | Coordinator 组件按拓扑序装配，`/control` 可干预 |
| 配置 | 分散的配置文件 | 单 TOML + `@ConfigInfo` 约束 + 首次启动全量模板 |

## 2. 分层视图

```
插件（lmili.json + plugin.yml）
   │  提交任务 / 查询指标
公共 API（lmili-api：fun.bm.mili.api、lmili.api.identity/threading/world/nexus/coordinator）
   │  属主识别 → 权限校验 → 配额计数
服务端运行时
   ├─ 调度层：MiliSchedulerHolder → SchedulingArchitecture → RegionTickPool
   ├─ 区域层：RegionTickDispatcher（DAG 切片 + EntityTickDispatcher）
   ├─ 运行层：UnifiedRuntime（自适应切片、work-stealing、RuntimeMetrics、长尾诊断）
   ├─ 控制层：MiliCoordinatorBootstrap（TPS 采样、IO 反馈环、策略广播）
   └─ 通道层：Nexus（可选，服务端↔客户端协同）
   │
paperweight fork 链：Folia → LMili(paper-server) → lmili-api(paper-api)
```

## 3. 已经接通的（可验证）

- **调度注册时机**：`DedicatedServer.loadPlugins()` 之前调用 `RegionizedServer.init()`，
  保证任何加载阶段（含 STARTUP）的插件启用时公共调度器已就绪；`initPostWorld` 的二次调用被
  幂等短路。启动顺序由 `lmili-server/src/minecraft/java` 下的源码承载（无 merged-v3 补丁）。
- **身份门槛**：`PluginIdentityBootstrap` 接线 `PluginEnableEvent/PluginDisableEvent`；
  无 `lmili.json` 或委托值不符 → 强制禁用并打印原因。
- **先激活后建上下文**：`buildContext()` 内先 `setStatus(ACTIVE)` 再
  `PluginRuntimeContext.forIdentity(...)`，避免运行时上下文固化 DISCOVERED 身份导致调度被拒。
- **热重载清理**：检测到同 PluginId 已有上下文时，先 `unloadPlugin` 再重建。
- **配置自检自愈**：`@ConfigInfo` range/choices 校验、50 条诊断上限、首次启动导出
  `lmili_global_config.example.toml`。
- **兼容桥**：`CraftScheduler.handle` 已被接管（补丁 `99-wire-lmili-schedulers`）。
- **观测面**：`/pld status`、`/bar`、`/control audit|components`、`/miperf`、`/heatmap`。


## 4. 与 Mili 生电分支的边界

不要混淆：Mili（生电分支）带 Carpet 兼容、红石与更新抑制类模块，配置形如 `mili_carpet_config.toml`；
LMili 没有这些模块，准入门槛是 `lmili.json`。看到这两类名词的文档描述的不是本工程。

## 5. 验证方式（复核用）

```bash
# 计数核对
ls lmili-server/minecraft-patches/merged-v3/*.patch | wc -l     # 32
ls lmili-server/paper-patches/merged-v3/*.patch | wc -l         # 7
ls lmili-server/paper-patches/merged-v3/features/*.patch | wc -l # 6
find lmili-server/src/main/java/fun/bm/mili/config/modules -name '*.java' | wc -l  # 80

# 构建与测试
./gradlew :lmili-server:compileJava
./gradlew :lmili-server:test
./gradlew :lmili-api:test
```

实服验收点：`[LMili][PluginID] Registered ... status=ACTIVE`、`/pld list` 能看到身份、
`/pld status <id>` 的 denials 为 0、`/stop` 干净收尾。
