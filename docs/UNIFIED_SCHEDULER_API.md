# LMili 统一调度 API 参考

本文是 `lmili-api` 中调度相关接口的完整参考，覆盖公共入口、插件维度调度器、实体/位置调度、
同步任务与约束、Threading 系列、安全模型与兼容桥。所有签名以当前源码为准。

## 1. 两个 `PluginScheduler`（消歧）

同名不同义，选错会拿不到想要的能力：

| 接口 | 包 | 获取方式 | 面向 |
| --- | --- | --- | --- |
| `fun.bm.mili.api.PluginScheduler` | 公共 API | `UnifiedSchedulerAPI.forCurrentPlugin()` / `forPlugin(PluginId)` | region / 位置感知：`runAt`、`forEntity`、`runSync` |
| `fun.bm.mili.lmili.api.threading.PluginScheduler` | Threading | `Threading.scheduler(spec)` | 延迟 / 周期：`schedule`、`scheduleWithFixedDelay`、`scheduleAtFixedRate` |

两者最终都汇入同一套共享调度设施（服务端 `SchedulingArchitecture`），不存在第二套调度器。

## 2. 入口 `Mili`

```java
static @NotNull Scheduler scheduler();   // 未初始化 → Noop（调用无效果、不抛异常）
static boolean isSupported();            // scheduler != null
static @NotNull String version();        // 当前实现 "5.0.0-public"；未初始化 "unknown"
static void registerScheduler(Scheduler); // 内部：RegionTickBootstrap 调用
static void resetScheduler();             // 内部：关闭时注销
```

Noop 的行为要清楚：`forEntity(...).run(...)` 静默丢弃，`runAsync`/`runDelayed` 静默丢弃。
**探测必须用 `isSupported()`，不能靠捕获异常。**

## 3. `Scheduler`（挂起式核心）

```java
@NotNull EntityScheduler forEntity(@NotNull Entity entity);
void runAt(@NotNull Location location, @NotNull Consumer<EntityTaskContext> task);
void runAsync(@NotNull Runnable task);
void runDelayed(@NotNull Runnable task, long delay, @NotNull TimeUnit unit); // delay<0 → IllegalArgumentException
default @NotNull CancellableTask runAsyncCancellable(@NotNull Runnable task);
default @NotNull CancellableTask runDelayedCancellable(@NotNull Runnable task, long delay, @NotNull TimeUnit unit);
@NotNull String version();
```

语义要点：

- `runAsync`：虚拟线程执行，阻塞操作会自动让出载体线程，适合 IO。
- `runDelayed`：交给权威调度器的真实延迟队列，等待期不占用 worker/虚拟线程；插件禁用时联锁取消。
- `runAt`：路由到该位置所在 region，在 region tick 上下文执行；任务本身跑在虚拟线程上，可用 `ctx` 的挂起能力。
- `runAsyncCancellable`/`runDelayedCancellable`：提交被拒绝时返回一个「已取消」句柄而不是抛异常。

## 4. `EntityScheduler` 与 `EntityTaskContext`

```java
public interface EntityScheduler {
    void run(@NotNull Consumer<EntityTaskContext> task);
    void runDelayed(@NotNull Consumer<EntityTaskContext> task, long delayTicks); // delayTicks>=0
}
```

```java
public final class EntityTaskContext {
    @NotNull Entity getEntity() throws EntityOrphanedException;
    <T> T withEntity(@NotNull EntityFunction<Entity, T> action) throws EntityOrphanedException;
    void checkAlive() throws EntityOrphanedException;
    <T> T awaitCrossRegion(@NotNull Location targetLocation,
                           @NotNull EntityFunction<EntityTaskContext, T> computation)
            throws EntityOrphanedException;
    @NotNull UUID uniqueId();
    @NotNull String worldName();

    @FunctionalInterface interface EntityFunction<T, R> { R apply(T t) throws EntityOrphanedException; }
}
```

- `getEntity()`：世界未加载 → `Reason.UNLOADED`；实体不存在或无效 → `Reason.REMOVED`。
- `awaitCrossRegion`：同 region 直接执行；跨 region 投递到目标 region 并挂起等待；
  取消/异常会被翻译成 `TELEPORTED_REGION` / `OTHER` 等 Reason。
- **受检异常**：`Consumer` 不声明 `EntityOrphanedException`，外层 catch 编不过；在回调里先
  `getEntity()`/`checkAlive()` 是唯一正确写法。

## 5. `CancellableTask`

```java
boolean cancel();        // true = 确实撤销（尚未开始）；false = 已在执行或已终结
boolean isCancelled();   // 含「提交被拒绝」造成的取消
boolean isDone();        // 失败与取消都算终态
CancellableTask NONE;    // 不可取消、永不终态（默认实现占位）
```

## 6. `UnifiedSchedulerAPI`（插件维度）

```java
static void initialize(SchedulerSecurityManager, PluginThreadMonitor); // 运行时调用
static @NotNull PluginScheduler forCurrentPlugin();   // 栈追踪/线程绑定识别属主
static @NotNull PluginScheduler forPlugin(@NotNull PluginId pluginId); // 会做权限校验
static @NotNull EntityScheduler forEntity(@NotNull Entity entity);
static @NotNull PluginScheduler forSystem();          // lmili.system
static boolean canCreateThread();                       // Thread 构造函数的安全钩子
static @Nullable PluginRuntimeContext currentPluginContext();
static @NotNull SchedulerMetrics metrics();
```

属主识别顺序：先看线程绑定的 owner（`LMili.currentOwner()`），否则栈扫描——跳过
`fun.bm.mili.*`、`org.bukkit.*`、`java.*`、`jdk.*`、`sun.*`，再按已启用插件主类包名前缀匹配；
识别不到就归 `lmili.system`。

`PluginScheduler`（`fun.bm.mili.api`）方法：

```java
void runAsync(Runnable task);
void runAt(Location location, Consumer<EntityTaskContext> task);
void runDelayed(Runnable task, long delay, TimeUnit unit);
@NotNull <T> SyncTaskResult<T> runSync(Supplier<T> task);
@NotNull <T> SyncTaskResult<T> runSync(Supplier<T> task, SyncTaskConstraints constraints);
@NotNull <T> SyncTaskResult<T> runAtSync(Location location, Supplier<T> task);
@NotNull SyncEntityScheduler forEntitySync(Entity entity);
@NotNull EntityScheduler forEntity(Entity entity);
@NotNull PluginId owner();
@NotNull UnifiedSchedulerAPI.SchedulerMetrics metrics();
```

`SchedulerMetrics`（record）：`owner, tasksSubmitted, tasksRunning, tasksQueued, tasksCompleted,
tasksFailed, averageExecutionNanos, rejectedCount`，附 `averageExecutionMs()` 与 `successRate()`。

## 7. 同步任务：`SyncTaskResult` 与 `SyncTaskConstraints`

```java
sealed interface SyncTaskResult<T> {
    boolean isSuccess();
    boolean isTimeout();          // Failure 的 timedOut 标志
    static <T> SyncTaskResult<T> success(@Nullable T value, long executionTimeNs);
    static <T> SyncTaskResult<T> failure(@NotNull String reason, @Nullable Throwable throwable);
    @Nullable T value();          // Failure 上抛 IllegalStateException
    @NotNull Optional<T> valueOpt();
    @NotNull String failureReason(); @Nullable Throwable exception();
    void recordExecutionTime(long nanos);
    // Success<T>(value, executionTimeNanos, unit) / Failure<T>(reason, throwable, executionTimeNanos, timedOut)
}
```

`SyncTaskConstraints` 预设与可配置项：

| 预设 | 超时 | 允许嵌套 | 允许 Bukkit API | 允许 NMS | 可中断 |
| --- | --- | --- | --- | --- | --- |
| `DEFAULT` | 5ms | 否 | 是 | 否 | 是 |
| `LENIENT` | 50ms | 否 | 是 | 否 | 是 |
| `STRICT` | 1ms | 否 | 否 | 否 | 是 |

Builder 可改：`timeout`、`allowNestedSync`、`allowBukkitApi`、`allowNmsAccess`、`interruptSensitive`、`description`。

执行语义（`SyncTaskExecutor`，单例）：

1. 非允许嵌套且当前已在同步任务中 → 直接返回失败（防死锁）。
2. `serverOverloaded && timeoutMs > 1` → 返回失败。
3. 若存在实体上下文且实体已失效 → 返回失败。
4. 执行后按耗时判定 success / timeout；超时看门狗是**单个共享守护线程**
   （`Mili-SyncTask-Watchdog`，100ms 轮询活动任务表），只对 `interruptSensitive` 任务生效。
5. 审计：耗时 > 1ms 或失败的任务写入插件 observability。

## 8. Threading 系列

```java
Threading.executor(PluginThreadSpec)      -> PluginExecutor
Threading.scheduler(PluginThreadSpec)     -> threading.PluginScheduler
Threading.scope()                         -> StructuredConcurrency
Threading.regionScheduler()               -> PluginRegionScheduler
Threading.spec(String namePrefix)         -> PluginThreadSpec
Threading.spec(Object pluginId, String namePrefix)
Threading.isAvailable() / version() / backend() / installBackend(...) / snapshotMetrics() / longTailEvents()
```

`threading.PluginScheduler`：

```java
ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit);
@NotNull <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit);
PluginCancellable scheduleWithFixedDelay(Runnable task, long period, TimeUnit unit);
PluginCancellable scheduleAtFixedRate(Runnable task, long period, TimeUnit unit);
void shutdown(); boolean isVirtual(); int activeTaskCount();
```

底层是 LMili 的 `VirtualThreadPool`，scheduler 本身是单线程语义。`PluginCancellable` 实现 `AutoCloseable`。

## 9. 安全模型

- `SchedulerSecurityManager(boolean enforce)`：`checkPluginPermission(PluginId)`、
  `allowThreadCreation(PluginId, purpose)`、`registerAllowedThreadGroup`、`isAllowedThread`、
  `isFrameworkThread`、`getSecurityState(PluginId)`（含违规计数）、`setEnforceMode`、`resetViolations`。
- `SecurityPolicy`：`strict()` / `permissive()` / builder；字段含 `allowPluginThreadCreation`、
  `allowPluginExecutorCreation`、`enforceMode`、`maxConcurrentTasksPerPlugin`、
  `maxQueuedTasksPerPlugin`、`defaultTaskTimeoutMs`、`auditLogging`。
- `SafeThread.create(owner|auto, target, purpose)` / `createThreadGroup(owner, name)` /
  `isSafeThread()`。创建前检查 `canCreateThread()`，无权时抛 `SecurityException` 并提示改用调度 API。

注意：`SafeThread` 在插件 `onEnable` 阶段此前会因取不到当前插件上下文抛
`NullPointerException: pluginId`，现已修复——识别不到属主时按 `lmili.system` 处理、
创建 daemon 线程并登记进 `PluginThreadMonitor`。早期仍建议用显式属主入口
`SafeThread.create(Plugin, target, purpose)`。

### 9.1 统一调度守卫 `SchedulerGuard`（防污染）

所有进入权威调度器的提交都先经过 `SchedulerGuard.admit(owner, source)` 这一**唯一
准入决策点**，桥接层不再各自实现规则。三类「无法归属到正常 runtime context」的属主
同样纳入受限名额，不再静默放行：身份未注册的提交（`onEnable` 窗口）有限额放行
（默认每属主 256）；`lmili.system` 计入全局在途上限（默认 8192）；Bukkit 兼容桥
查不到属主的提交单独归入 anonymous 名额（默认 256），不占用 system 份额。已注册属主
按**实时** `status`/`type` 推导的 `SchedulerDomain` 做并发闸门（真正消费
`maxConcurrentTasks`，而非只做展示），再叠加 runtime context 的资源配额。
拒绝立即抛 `SecurityException`，绝不排队等待——适配层常对提交结果 `future.join()`，
阻塞即死锁。三类名额在任务终态回调中配对释放，计数可经 `snapshot()` 观测。

### 9.2 `SecurityPolicy` 现已接线

`SecurityPolicy` 过去全仓无引用（死配置）：`allowThreadCreation` 等字段不改变行为。
现在 `BuiltInComponents.registerObservability` 装配时应用策略，默认 `strict()`
（enforce=true，违规拦截），并保留降级开关 `-Dlmili.security.policy=permissive`
回退到仅审计，便于排查对既有插件的影响。框架线程判定同时改为**显式前缀白名单**
（`registerFrameworkThreadPrefix`），不再用「线程名包含 Scheduler」这类可伪造规则。

守卫的三类名额阈值亦可通过系统属性现场调整：`-Dlmili.guard.provisionalPerOwner=`
（未注册属主临时放行上限）、`-Dlmili.guard.systemInflight=`（`lmili.system` 在途上限）、
`-Dlmili.guard.anonymousInflight=`（兼容桥未知属主上限）；传 `<=0` 表示不限制。

### 9.3 受管内部执行器 `ManagedExecutors`

服务端中间层曾各自 `Executors.newXxx`（区域任务 ID 清理、区块桥、保活、Nexus 计算……），
问题不在自建线程本身，而在**生命周期不互通**：关闭路径散落、关服后残留、诊断无法看全。
`fun.bm.mili.lmili.runtime.exec.ManagedExecutors` 提供统一入口：命名前缀
`LMili-Managed-<name>`、daemon 语义、同名拒绝注册（避免静默替换）、`snapshot()` 观测，
以及由中间层枢纽（`MiliOptimizations.shutdown`）调用的 `shutdownAll()` 兜底收尾。
除 executor 外也支持**裸线程**（`daemonThread`/`registerThread`）：这类「一条循环线程」
而非 executor 的后台，关停语义不同（interrupt + 有界 join），因此单独登记、同样兜底。
已收编：区域任务 ID 清理、`ChunkRegionBridge`、`AsyncKeepaliveManager`、
`MemoryOptimizer`、`AutoUpdateHelper`、`MiliChunkSystem` 异步池、
跨 region 事件分发（裸线程），以及 Bukkit 兼容桥预启用兜底池（该池同时纳入
`SchedulerGuard` 准入计数）。受管线程统一使用 `LMili-Managed-` 前缀，可被
`SchedulerSecurityManager.registerFrameworkThreadPrefix` 识别为框架线程。
插件任务仍必须走 `Mili.scheduler()`，本注册表不接管插件提交路径。

### 9.4 预启用兜底池纳入治理

`BukkitSchedulerBridge` 在统一调度器就绪前使用的异步兜底池，此前完全不过守卫
（无计数、无上限），是「污染统一任务管理器」的隐蔽入口。现与正常路径共用同一套
`SchedulerGuard` 准入与名额释放；同源的同步兜底仍走全局 tick 线程，不阻塞启动。

## 10. 兼容桥 `BukkitSchedulerBridge`

Folia 把 `CraftScheduler.handle` 改成无条件抛 `UnsupportedOperationException`，本桥接管它：

| 原调用 | 落点 |
| --- | --- |
| `runTask` / `runTaskLater` / `runTaskTimer`（sync 系） | 全局 tick 线程（`RegionizedServer.addTask`），延迟/周期由真实延迟队列驱动 |
| `runTaskAsynchronously` 系 | LMili worker，受属主准入、配额与句柄追踪约束 |

周期任务自重排（本轮完成后才排下一轮），单轮超时不会叠加并发。单任务异常吞掉并记日志，
不影响调用线程；周期任务单轮失败不终止整条链。可在任意线程调用。

## 11. 按世界调度（world 包）

```java
WorldSchedulerAPI.runAsync(World, Runnable);
WorldSchedulerAPI.runAt(World, Location, Consumer<WorldTaskContext>);
WorldSchedulerAPI.runDelayed(World, Runnable, long, TimeUnit);
WorldSchedulerAPI.runSync(World, Supplier<T>) -> WorldSyncTaskResult<T>;
WorldSchedulerAPI.runAtSync(World, Location, Supplier<T>);
WorldSchedulerAPI.forEntity(World, Entity) -> EntityScheduler;
WorldSchedulerAPI.registerWorld/unregisterWorld/metrics(World);

MiliWorlds.forWorld(World); MiliWorlds.getWorldConfig/setWorldConfig(World, WorldTickConfig);
MiliWorlds.getRegisteredWorlds(); MiliWorlds.isSupported(); MiliWorlds.version();
```

多世界插件（典型 Multiverse-Core）适配时使用这一组；未注册的世界走 Noop 实现。

## 12. 反模式清单

- 自建 `Thread` / `Executors` / `ScheduledExecutorService`（除 `Threading` 系列）。
- 在插件禁用前不保存 `CancellableTask`，或依赖 `Thread.sleep` 实现延迟。
- 在 `load: STARTUP` 插件的 `onEnable` 里提交任务。（已解除：LMili 调度器先于所有插件启用就绪，见 [WIKI.md](WIKI.md) 启动顺序时间线）
- 用 `runSync` 做 IO 或跨 region 访问。
- 假设 `Mili.scheduler()` 一定非 Noop（标准启动路径下不会；非标准路径下会静默丢弃）。
- 用 `runDelayed` 的返回值（void）做取消——请改用 `runDelayedCancellable`。
