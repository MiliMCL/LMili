# LMili 核心插件开发指南

面向 Paper/Folia/Bukkit 插件作者的 LMili 原生接入指南。所有 API 名称、字段名与行为均以当前仓库代码为准，
与旧文档冲突时以本文和代码为准。

## 0. 先记住三条硬规则

1. **JAR 根目录必须有 `lmili.json`**，且 `schedulerDelegation` 为 `LMILI_REQUIRED`，否则插件在 enable 阶段被强制禁用。（服主可开 `misc.disable-check.disable-mili-compatibility-check=true` 跳过此准入检查、只警告放行，风险自担；插件作者不要依赖它。）
2. **不要自建线程**（`new Thread` / `Executors` / `ScheduledExecutorService`）。统一走 `Mili.scheduler()` 或 `Threading`。
3. **任何加载阶段的插件都可以直接提交任务**。LMili 的统一调度器与公共调度 API 在 `loadPlugins` 之前就已引导完成（含 `load: STARTUP` 插件），`onEnable` 里不需要 `isSupported()` 试探或轮询等待；只有非标准启动路径才可能遇到未就绪场景。

## 1. 最小可运行插件

`plugin.yml`：

```yaml
name: MyPlugin
version: 1.0.0
main: fun.bm.myplugin.MyPlugin
api-version: '1.21'
mili-supported: true          # 信息性标记，不是准入门槛
folia-supported: true         # Folia 的标记检查已被 LMili 移除，写不写都行
```

`lmili.json`（JAR 根目录，与 `plugin.yml` 并列）：

```json
{
  "id": "myplugin.plugin",
  "name": "My Plugin",
  "version": "1.0.0",
  "publisher": "myplugin",
  "type": "plugin",
  "dependencies": [],
  "schedulerDelegation": "LMILI_REQUIRED"
}
```

主类继承 `JavaPlugin` 即可，不需要继承任何 LMili 基类：

```java
public final class MyPlugin extends JavaPlugin {
    @Override public void onEnable() {
        // LMili 调度器先于所有插件启用就绪，可直接提交任务；
        // 仅在非标准启动路径才需要 Mili.isSupported() 防御性判断。
        Mili.scheduler().runAsync(() -> { /* ... */ });
    }
}
```

构建依赖（`compileOnly` 即可，服务端自带 API 面）：

```kotlin
dependencies {
    compileOnly("io.github.xucy10:lmili-api:26.2-R0.2")   // Central 最新；解析不到时改用本地 :lmili-api 产物
}
```

> 引入前先看 [README 的 API 分层说明](../README.md#插件接入)：中央已发布的 `26.2-R0.1`（2026-08-14）
> 早于 `CancellableTask`（2026-08-25）与 `UnifiedSchedulerAPI` 的引入，引用这些类会运行期
> `NoClassDefFoundError`。判别手里这份 API 是否完整，看 `fun/bm/mili/api/` 下有没有这两个类。

## 2. lmili.json 详解

| 字段 | 必填 | 取值与语义 |
| --- | --- | --- |
| `id` | 是 | 规范 ID：`publisher.plugin`，可再加 `.addon` 段；每段 `[a-z0-9][a-z0-9._-]*`；至少两段；UTF-8 ≤ 255 字节；严格小写 |
| `name` | 是 | 人类可读名 |
| `version` | 是 | 建议 SemVer |
| `publisher` | 是 | 发布者 ID（当前仅元数据） |
| `type` | 否 | `plugin`（缺省）/ `addon` |
| `parent` | addon 必填 | 必须是合法 ID；运行时按 `SchedulerDomain.forAddon(id, parentId)` 继承父调度域 |
| `dependencies` | 否 | 字符串列表，addon ID |
| `trust` | 否 | 声明用；运行期一律从 `UNKNOWN` 起步，声明 `VERIFIED` 也不会被采纳 |
| `schedulerDelegation` | 否 | 只有 `LMILI_REQUIRED`；不写等价于写了它，写历史值也会被映射成它 |
| `resourcePack` | 否 | `true` = 该插件获得一条独占的资源包线程通道（默认 `false`） |

ID 大小写敏感是刻意的：`parse()` 不做静默改写，两个只差大小写的字符串是两个身份。
`PluginId.normalize()` / `tryNormalize()`（trim + ASCII 小写 + `_` → `-`）只服务于遗留命名映射与调度 API 未解析出 ID 时的兜底；它**不是准入路径**——缺 `lmili.json` 的插件仍然会被禁用。

插件构建时记得让资源文件里的 `${version}` 之类占位符被过滤，否则 `version` 会是字面量。

## 3. 调度 API

### 3.1 入口选择

| 场景 | 入口 |
| --- | --- |
| 一般异步/延迟/位置/实体任务 | `Mili.scheduler()` |
| 需要插件归属、配额、指标的调用 | `UnifiedSchedulerAPI.forCurrentPlugin()` / `forPlugin(PluginId)` |
| 周期 / 固定速率 | `Threading.scheduler(Threading.spec(pluginId, "name"))` |
| 少量受控平台线程（不推荐） | `SafeThread.create(owner, target, purpose)` |

`Mili` 的三个静态方法：`scheduler()`（未初始化返回 Noop，不抛异常）、`isSupported()`、`version()`
（当前实现返回 `5.0.0-public`，出处 `api/internal/PublicSchedulerAdapter.java`）。

### 3.2 异步与延迟

```java
Mili.scheduler().runAsync(() -> saveToDatabase());

CancellableTask h = Mili.scheduler().runDelayedCancellable(() -> refresh(), 30, TimeUnit.SECONDS);
if (h.cancel()) { /* 到期前撤销成功 */ }
```

`runDelayed` 的任务交给权威调度器的真实延迟队列，等待期间**不占用 worker 或虚拟线程**，
并且会随插件禁用被联锁取消。`runAsync`/`runDelayed` 提交被拒绝时不抛异常，只记日志；
`runAsyncCancellable`/`runDelayedCancellable` 则以「已取消的句柄」表达同一语义。

### 3.3 位置与实体

```java
Mili.scheduler().runAt(loc, ctx -> { /* 在该位置所在 region 的 tick 上下文执行 */ });

Mili.scheduler().forEntity(entity).run(ctx -> {
    Entity e = ctx.getEntity();                    // 消失则抛 EntityOrphanedException
    ctx.withEntity(ent -> ent.getHealth());
    ctx.checkAlive();
});

// 延迟以 tick 计（20 TPS），实体中途消失则在执行时抛 EntityOrphanedException
Mili.scheduler().forEntity(entity).runDelayed(ctx -> tickOne(ctx), 5);
```

**受检异常的坑**：`EntityOrphanedException` 是受检异常，而 `run(Consumer<EntityTaskContext>)` 的
`Consumer` 并不声明它，所以不能写 `try { scheduler.run(...) } catch (EntityOrphanedException e)`。
正确姿势是在回调内部先 `ctx.getEntity()` 或 `checkAlive()`——既做了存活校验，又让 catch 编译通过。

### 3.4 跨 region 挂起

```java
String name = ctx.awaitCrossRegion(otherLocation, c -> ((Player) c.getEntity()).getName());
```

同 region 直接执行；跨 region 时把计算投到目标 region 并挂起虚拟线程（不阻塞载体线程）。
等待期间实体消失会抛 `EntityOrphanedException`。

### 3.5 同步任务

```java
SyncTaskResult<String> r = UnifiedSchedulerAPI.forCurrentPlugin()
        .runSync(() -> cache.getIfPresent(key));
if (r.isSuccess()) { return r.valueOpt(); }
getLogger().warning("sync task failed: " + r.failureReason());

// 自定义约束
SyncTaskConstraints c = SyncTaskConstraints.builder()
        .timeout(10, TimeUnit.MILLISECONDS)
        .description("cache read")
        .build();
```

三档预设：`DEFAULT`（5ms，允许 Bukkit API、禁止嵌套）、`LENIENT`（50ms）、`STRICT`（1ms，连 Bukkit API 也禁）。
执行机制上：嵌套同步任务直接返回失败结果（防死锁）；服务器被标记过载时返回失败；超时由共享看门狗线程
（`Mili-SyncTask-Watchdog`，100ms 轮询）中断任务线程并返回 timeout 结果。慢任务或失败任务会写入插件的
observability 上下文。

同步任务适用「快速查询、读缓存、访问不可变数据」，**不适合 IO、长计算、跨 region 访问**。

### 3.6 Threading 系列（周期任务）

```java
PluginScheduler s = Threading.scheduler(Threading.spec(pluginId, "worker"));
PluginCancellable t = s.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
t.close();   // PluginCancellable 实现 AutoCloseable
```

`fun.bm.mili.lmili.api.threading.PluginScheduler` 与 `fun.bm.mili.api.PluginScheduler` 同名但语义不同：
前者面向延迟/周期（`schedule` / `scheduleWithFixedDelay` / `scheduleAtFixedRate`），后者面向位置/实体
（`runAt` / `forEntity` / `runSync`）。两者最终汇入同一套共享调度设施。

## 4. 兼容既有插件（BukkitSchedulerBridge）

如果插件拿不到源码、只能用 `Bukkit.getScheduler()`：LMili 把 `CraftScheduler.handle` 接了过来
（Folia 原本在这里无条件抛 `UnsupportedOperationException`）。映射关系：

- 同步 `runTask*` → 全局 tick 线程（LMili/Folia 下唯一的全局串行点，对应 Paper 的「主线程」）；
- 异步 `runTaskAsynchronously*` → LMili worker；
- 周期任务自重排（本轮执行完才排下一轮），单轮超时不会叠加并发。

这是一条可用但不推荐的兼容路径。任务仍会计入插件指标（`/pld status <id>` 可见），
插件禁用时由桥联锁取消。

## 5. 生命周期与启动顺序

实际顺序（有补丁保证）：

```
DedicatedServer.initServer()
  ├─ ConfigManager.loadConfigFiles()      （配置与 GlobalConfiguration 就绪，TickRegions.init 建 scheduler）
  └─ RegionizedServer.init()              （LMili 补丁：提前到插件加载之前）
        ├─ TickRegions.start()
        │     └─ RegionTickBootstrap.init()
        │           ├─ 复用 MiliSchedulerHolder 共享 scheduler（worker 已在运行）
        │           ├─ 装配 UnifiedRuntime / RuntimeMetrics / 长尾诊断 / 协调器组件
        │           └─ Mili.registerScheduler(new PublicSchedulerAdapter(scheduler))
        └─ RegionizedServerInitEvent
loadPlugins()
enablePlugins(STARTUP)                    ← 此时 Mili.scheduler() 已可用
...世界加载...
MinecraftServer.initPostWorld()
  └─ RegionizedServer.init()（幂等短路）→ enablePlugins(POSTWORLD)
```

因此：

- `load: STARTUP` 与 `load: POSTWORLD` 插件在 `onEnable` 里都能直接调用 `Mili.scheduler()` 提交任务，不需要试探或等待；
- 仍然存在兼容桥的「预就绪兜底池」逻辑（供非标准启动路径与极端时序使用），正常情况下不会再触发；
- 若某次改动把公共 API 注册又挪回插件启用之后，`Mili.scheduler()` 会退回 Noop 并静默丢弃任务，这是要避免的回归点。

## 6. 常见坑（实测结论）

- **`SafeThread.create(Runnable, String)` 在插件 `onEnable` 阶段会抛 `NullPointerException: pluginId`**
  （安全检查取不到当前插件上下文）——已修：识别不到属主时回落 `lmili.system`，不再抛 NPE；
  线程为 daemon、登记进 `PluginThreadMonitor`、带未捕获异常日志。早期仍建议用显式属主入口
  `SafeThread.create(Plugin, target, purpose)`。
- **延迟/周期任务在身份未注册时会退回 `lmili.system` 归属**，一旦以 system 启动就一直是 system。
  对这类任务做就绪门控：身份未就绪时先 pending，由 `onEnable` 挂的每 tick 探针确认注册完成后再重放。
  异步/同步提交**不能排队**（调用方常 `future.join()`，排队即死锁）；现已由
  `PluginSchedulerBridge.checkAdmission()` 保证不排队：身份未注册时按已解析 id 临时放行，
  注册完成后自动回到 lifecycle / 配额治理。
- **阴影化（shade/relocate）带 JNI 的依赖会炸**：sqlite-jdbc 这类 native 库必须保持原包名 `org.sqlite`，
  否则运行期报 `_open_utf8` 找不到符号；HikariCP、MySQL 驱动可以放心 relocate。
- **`Thread.sleep` 换成 `runDelayed`/`asyncLater`**；Redis/RabbitMQ 的重试改走周期检查。
- 配置 `lmili_config.toml` 的字段若标了 `@HotReloadUnsupported`，热重载只改磁盘，运行态维持到下次重启。

## 7. 验证清单

- [ ] `lmili.json` 存在，`id` 符合规则，`schedulerDelegation` 为 `LMILI_REQUIRED`
- [ ] 日志出现 `[LMili][PluginID] Registered <name> (lmili.json) id=<id> ... status=ACTIVE type=PLUGIN`
- [ ] `/pld status <id>` 能看到 submitted/completed 递增、denials 为 0
- [ ] `/stop` 干净收尾，无残留自建线程
- [ ] 没有 `SecurityException ... cannot submit scheduler tasks`
