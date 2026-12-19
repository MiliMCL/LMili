# LMili Wiki（架构速查与常见坑）

## 一、五张卡片记住架构

**区域线程模型。** 世界被切成 32×32 chunk 的 region，每个 region 在自己的线程上下文里 tick。
LMili/Folia 下**没有「主线程」**，唯一的全局串行点是全局 tick 线程（`RegionizedServer.addTask`）。
所有需要「主线程语义」的操作都必须落到那里。

**一个调度器。** `MiliSchedulerHolder` 持有共享实例（由 Folia 区域 tick 路径首先创建），
`RegionTickBootstrap.init()` 复用它并装配 UnifiedRuntime，然后
`Mili.registerScheduler(new PublicSchedulerAdapter(...))` 把公共 API 指向它。
历史上曾自建第二套 scheduler（双 runtime：两套 worker 池、两套 work-stealing、两套阻塞隔离），已废弃。

**身份派生权限。** 插件任务的能力不取决于它调了什么 API，而取决于它注册后的身份状态：
`ACTIVE`/`OBSERVE` 才有 `canSchedule()`。调度域、配额、权限都由身份派生，
所以「先激活、后建上下文」是硬性顺序。

**兼容桥是桥不是路。** `CraftScheduler.handle` 在 Folia 下会抛异常，LMili 接管后把同步系列
投到全局 tick 线程、异步系列投到 worker。既有插件因此可用，但新代码应该直接用 `Mili.scheduler()`。

**配置即 TOML。** 单文件 `lmili_config.toml`，字段级 `@ConfigInfo` 约束 + 首次启动导出全量模板。

## 二、启动顺序时间线

```
DedicatedServer.initServer()
  ├─ ConfigManager.loadConfigFiles()      （配置就绪，TickRegions.init 建 scheduler）
  └─ RegionizedServer.init()              （LMili 补丁：提到插件加载之前）
       └─ TickRegions.start()
            └─ RegionTickBootstrap.init()
                 ├─ RegionTickDispatcher.init()（DAG + 实体分发）
                 ├─ MiliSchedulerHolder.get()（复用共享 scheduler）
                 ├─ installUnifiedRuntime()（自适应切片/指标/长尾诊断）
                 ├─ Mili.registerScheduler(PublicSchedulerAdapter)
                 └─ MiliCoordinatorBootstrap.start()
loadPlugins()
enablePlugins(STARTUP)                  ← 此时 Mili.scheduler() 已可用
...世界加载...
MinecraftServer.initPostWorld()
  └─ RegionizedServer.init()（幂等短路）→ enablePlugins(POSTWORLD)
```

公共调度器在 `loadPlugins` 之前就绪，因此任何加载阶段的插件（含 `load: STARTUP`）都能在 `onEnable`
直接提交任务，不需要试探或等待。`RegionizedServer.init()` 与 `TickRegions.start()` 均做了幂等处理，
`initPostWorld` 的二次调用只会短路。

## 三、调度 API 选择树

```
需要调度？
├─ 新代码
│   ├─ 一次性异步 / 延迟 / 位置 / 实体 → Mili.scheduler() 或 UnifiedSchedulerAPI.forPlugin(id)
│   ├─ 要配额与指标                    → UnifiedSchedulerAPI.forCurrentPlugin()
│   ├─ 固定速率 / 固定延迟             → Threading.scheduler(Threading.spec(id, name))
│   └─ 按世界调度                      → WorldSchedulerAPI / MiliWorlds
└─ 真的需要平台线程                   → SafeThread.create(...)（先在 onEnable 之外验证可行性）
```

## 四、配置速查

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `experiment.region_tick_pool.chunk-parallel-mode` | `parallel` | `serial` 保持 Folia 原版时序 |
| `experiment.region_tick_pool.worker-count` | `0` = CPU-1（最小 2） | 调小可降内存/上下文切换 |
| `experiment.region_tick_pool.max-workers-per-region` | `0` = worker-count/2（最小 1） | 单 region 并发上限 |
| `experiment.region_tick_pool.parallelism-threshold` | `4` | chunk 数低于此值不并行 |
| `experiment.region_tick_pool.use-unified-runtime` | `true` | 关闭退回旧贪心路径且指标链断开 |
| `experiment.region_tick_pool.entity-dependency-order` | `true` | 载具→乘客拓扑排序 |

标注 `@HotReloadUnsupported` 的字段热重载只改磁盘。配置文件首次启动会生成
`lmili_global_config.example.toml`，含全部键的默认值与中文说明。

## 五、命令速查

| 命令 | 用途 |
| --- | --- |
| `/pld list\|info\|conflicts\|observe\|enable\|disable\|tasks\|status` | 身份管理（`/pluginid` 同义） |
| `/bar tps\|memory\|region` | 状态条 |
| `/control status\|components\|schedulermode\|ioworkers\|parallel\|throttle\|degrade\|restore\|rollback\|audit` | 运行时控制 |
| `/lmiliconfig reload\|set\|reset\|open-gui\|submit\|clean\|reset-comments` | 配置管理（命令名 = 模块名 + `config`） |
| `/tpsstability`、`/miperf`、`/heatmap`、`/portal`、`/nexusdiag` | 专项工具 |

## 六、常见坑

**实体消失异常编不过。** `EntityOrphanedException` 是受检异常，`Consumer<EntityTaskContext>` 不声明它。
在回调里先 `ctx.getEntity()`/`checkAlive()`，catch 才合法。

**忘了 `isSupported()` 探测。** 标准启动路径下不再需要：调度器先于所有插件启用就绪。仅当跑在非标准
启动路径（或未来改动把注册又挪后）时，`Mili.scheduler()` 才会是 Noop 并静默丢弃任务。

**STARTUP 插件提交任务。** 现在可以：LMili 在 `loadPlugins` 之前就完成了公共调度器注册，
`BukkitSchedulerBridge` 的预就绪兜底池只在异常时序下生效。

**SafeThread 在 onEnable 里不可用。** 已修：识别不到属主时回落 `lmili.system`，不再抛
`NullPointerException: pluginId`；创建的线程是 daemon、登记进 `PluginThreadMonitor`、带未捕获异常日志。
早期仍建议优先显式指定属主（`SafeThread.create(Plugin, ...)`）或改用调度 API。

**把异步/同步提交排队等身份就绪。** `PluginSchedulerBridge.checkAdmission()` 的原则是不排队、不阻塞：
身份未注册（onEnable 窗口）时按已解析的 PluginId 临时放行，身份注册后自动回到 lifecycle/配额治理。
延迟/周期任务才需要 pending + 每 tick 探针重放（异步/同步若排队，`future.join()` 会直接把
Server 线程锁死）。

**shade 了 JNI 依赖。** sqlite-jdbc 必须保持 `org.sqlite` 原包名，否则运行期 native 符号找不到。

**用 `/plugins` 找身份命令。** LMili 用 `/pluginid`（别名 `/pld`），因为 Paper 已占用 `plugins` 字面量。

**把 `/pld status` 的数字当故障。** 空闲时 submitted 也会涨（周期任务自重排计入插件名下）；
判断问题看 denials 与 failed。

**chunk-parallel-mode=parallel 的时序差异。** 跨 chunk 红石同步等玩法请改 `serial`，这是定位取舍不是 bug。

## 七、验证与观测

- 启动日志：`[LMili][PluginID] Registered <name> (lmili.json) id=<id> ... status=ACTIVE type=PLUGIN`
- 运行中：`/pld status <id>` 看 submitted/completed/failed/denials 与 resource quota
- 出问题：`/control audit`、`/control degrade`、`/miperf`、`/heatmap`
- 服务端自检：`:lmili-server:test`；Nexus 相关测试见 [nexus/BUILD_AND_TEST.md](nexus/BUILD_AND_TEST.md)

## 八、相关文档

- [LMili 项目介绍](LMili项目介绍.md)
- [核心插件开发指南](LMili核心插件开发指南.md)
- [统一调度 API 参考](UNIFIED_SCHEDULER_API.md)
- [插件身份系统](Plugin-Identity-System-zh.md)
- [配置格式说明](CONFIG_FORMAT.md)
- [补丁维护指南](PATCH_MAINTENANCE_GUIDE.md)
- [项目定位与现状](../README.md)
