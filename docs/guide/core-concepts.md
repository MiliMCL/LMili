# 核心概念

五张卡片记住 LMili 的架构（详见[架构速查 WIKI](/WIKI)）。

## 区域线程模型

世界被切成 32×32 chunk 的 region，每个 region 在自己的线程上下文里 tick。
LMili/Folia 下**没有「主线程」**，唯一的全局串行点是全局 tick 线程
（`RegionizedServer.addTask`）。所有需要「主线程语义」的操作都必须落到那里。

## 一个调度器（统一调度权威）

`MiliSchedulerHolder` 持有共享实例（由 Folia 区域 tick 路径首先创建），
`RegionTickBootstrap.init()` 复用它并装配 UnifiedRuntime，然后
`Mili.registerScheduler(new PublicSchedulerAdapter(...))` 把公共 API 指向它。
历史上曾自建第二套 scheduler（双 runtime），已废弃。

所有插件任务只能经 `Mili.scheduler()` / `UnifiedSchedulerAPI` 提交：同步任务落在
全局 tick 线程，异步任务走统一 worker，位置/实体任务路由进对应 region。签名与约束
见[统一调度 API 参考](/UNIFIED_SCHEDULER_API)。

```java
// 兼容检查：启动早期 scheduler 是 Noop，探测必须用它
if (Mili.isSupported()) { /* ... */ }

// 全局异步 / 延迟
Mili.scheduler().runAsync(() -> { /* IO、阻塞操作 */ });
CancellableTask handle = Mili.scheduler().runDelayedCancellable(() -> doWork(), 5, TimeUnit.SECONDS);
handle.cancel();

// 位置 / 实体（挂起式，写在虚拟线程上，看起来像同步代码）
Mili.scheduler().runAt(location, ctx -> { /* 在该位置所在 region 执行 */ });
```

要点：同步任务默认 5ms 超时（`SyncTaskConstraints.DEFAULT`），禁止嵌套同步；
插件不得自建线程，确实需要时用 `SafeThread.create(owner, target, purpose)`。

## 身份派生权限（插件身份）

插件任务的能力不取决于它调了什么 API，而取决于它注册后的身份状态：
`ACTIVE`/`OBSERVE` 才有 `canSchedule()`。调度域、配额、权限都由身份派生，
所以「先激活、后建上下文」是硬性顺序。

准入门槛是 JAR 根目录的 `lmili.json`：缺文件、必填字段不全或 ID 不合法，插件会在
enable 阶段被**强制禁用**并打印原因；`schedulerDelegation` 唯一合法值是
`LMILI_REQUIRED`（历史值一律映射为它）。`plugin.yml` 的 `mili-supported: true`
只是信息性标记，不影响能否加载。字段与 ID 规则见
[插件身份系统](/Plugin-Identity-System-zh)。

## 兼容桥是桥不是路

`CraftScheduler.handle` 在 Folia 下会抛异常，LMili 接管后把同步系列投到全局 tick
线程、异步系列投到 worker。既有插件因此可用，但新代码应该直接用 `Mili.scheduler()`。

## 配置即 TOML

单文件 `lmili_config.toml`，字段级 `@ConfigInfo` 约束（越界值改回默认并记 WARN）+
首次启动导出全量模板。格式与自愈行为见[配置格式说明](/CONFIG_FORMAT)。

## 中央协调器与 Nexus

- **中央协调器**：TPS 采样、IO 反馈环、自适应切片、策略广播按依赖拓扑序装配，
  经 `/control` 暴露给运维，插件侧通过 `Coordinator` 接口受限访问。见
  [中央协调器](/CENTRAL_COORDINATOR)。
- **Nexus**：可选的服务端—客户端协同通道（频道 `lmili:nexus`，协议 2.2），
  默认拒绝、能力位双向声明，插件侧入口是 `Nexus.get()` / `NexusApi`。见
  [Nexus 文档](/nexus/README)。
