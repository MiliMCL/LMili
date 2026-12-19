# LMili 插件统一管理与核心能力开放设计

本文回答一个总问题：在保持「统一调度、统一管理」这条 LMili 根本红线的前提下，如何把区块调度、内容时间刻、渲染下发与预加载、运行时插件加载等能力开放给插件生态，同时用足够的隔离与运行时检查挡住恶意或不合理的插件实现。文的写法以当前源码为准，所有关键论断都给出文件与行号，便于落地时逐条核对。本文是设计文档；面向插件开发者的对外契约另见《LMili插件开发者契约》。

## 一、现状基线

LMili 目前已经具备一套以身份为核心的插件治理骨架。插件的 `lmili.json` 由 `lmili-api/src/main/java/fun/bm/mili/lmili/api/identity/LmiliJsonLoader.java` 解析，必填字段为 id、name、version、publisher（第 87 至 94 行），可选字段覆盖 type、parent、dependencies、permissions、trust、schedulerDelegation 与 resourcePack（第 103 至 158 行），解析结果承载于 `Loaded`（第 172 至 234 行）。`SchedulerDelegation.parse()` 位于 `SchedulerDelegation.java` 第 27 至 40 行，历史上任何取值都被映射为 `LMILI_REQUIRED`，也就是说委托策略今天事实上只有一个值。身份注册发生在 `lmili-server/src/main/java/fun/bm/mili/identity/PluginIdentityBootstrap.java`：它监听 `PluginEnableEvent` 的 MONITOR 阶段（install 第 75 至 83 行），在 `handlePluginEnable`（第 125 至 258 行）里完成缺失元数据拒绝、委托校验、重复实例拒绝与热重载清理，随后才调用 identity manager 注册。这个时序意味着一个关键事实：Bukkit 已经完成主类加载与 `onEnable` 之后，LMili 才开始做校验，前置检查目前并不存在。

状态机由 `LifecycleState.java` 第 10 至 30 行与 `PluginStatus.java` 第 32 至 72 行定义，只有 ACTIVE 与 OBSERVE 允许提交调度（`canSchedule()` 第 70 至 72 行）。越权提交的拒绝点分布在 `PluginRuntimeContext.java` 第 160 至 173 行、`SchedulerSecurityManager.java` 第 85 至 112 行、`SchedulerGuard.java` 第 209 至 211 行与 `PluginSchedulerBridge.java` 第 295 行，全部以 SecurityException 立即失败，不排队等待。线程侧的管控同样已经存在：`SafeThread.java` 第 73 至 96 行是唯一的合法自建线程入口，`UnifiedSchedulerAPI.canCreateThread`（第 156 至 160 行）与 `SchedulerSecurityManager.allowThreadCreation`（第 131 至 154 行）构成准入，框架线程改用显式前缀白名单（第 67 至 69 行），策略装配在 `BuiltInComponents.registerObservability` 中默认 strict。

调度 API 的面子已经比较完整。公共入口是 `fun.bm.mili.api.Mili`（scheduler 第 26 行、isSupported 第 37 行、registerScheduler 第 59 行），核心接口 `Scheduler` 提供 forEntity、runAt、runAsync、runDelayed 与两个可取消变体（第 32 至 109 行），实体维度是 `EntityScheduler.run/runDelayed`（第 34、45 行），插件维度是 `UnifiedSchedulerAPI.forCurrentPlugin/forPlugin/forEntity/forSystem`（第 78 至 134 行），同步任务是 `SyncTaskExecutor` 单例加 `SyncTaskConstraints` 预设（DEFAULT 5ms、LENIENT 50ms、STRICT 1ms）。实现侧，`MiliSchedulerImpl.submitRegionTask`（第 501 行起）经 `submitToRegionQueue`（第 522 行）调用 `RegionizedTaskQueue.queueOrExecuteTickTask`（`lmili-server/src/minecraft/java/io/papermc/paper/threadedregions/RegionizedTaskQueue.java` 第 75、80 行）把任务投进目标区域的 tick 队列，区域上下文由 `RegionTask.RegionContext`（`RegionTask.java` 第 80 至 91 行）携带；全局串行点是 `RegionizedServer.addTask`（`lmili-server/src/minecraft/java/io/papermc/paper/threadedregions/RegionizedServer.java` 第 85 至 88 行）。Bukkit 兼容桥 `PluginSchedulerBridge` 与 `BukkitSchedulerBridge` 负责把旧调度调用翻译到上述设施，并统一经过 `SchedulerGuard.admit` 唯一准入（docs/UNIFIED_SCHEDULER_API.md 第 198 至 208 行）。

已经有、但今天没有真正接线的能力也要说清楚。`fun.bm.mili.api.world.WorldScheduler` 与 `MiliWorlds` 只有 API 与 Noop 实现，服务端 registry 并未装配（参见 `MiliWorlds.forWorld` 与 `WorldScheduler` 全部方法）。Nexus 通道已存在：协议文档 `docs/nexus/PROTOCOL.md` 定义了频道 `lmili:nexus`、主版本 2 次版本 2 与 Exact Lock 策略（第 5 至 14 行），线类型表覆盖握手、计算、区块订阅与状态推送、媒体、事件通知、资源包与透传（第 43 至 73 行）；区块预加载已有 REQUESTED→GENERATED→ACKED 三态闭环，但消息只带坐标与计数，没有任何方块状态或物品标识字段；资源包服务只下发元数据（id、url、sha1、size），不接管下载。此外，全仓搜索不到 CraftEngine 的集成代码与 jera 相关约定，CraftEngine 目前只作为调度器注释里的典型受影响方出现，因此「新增内容原生嵌入」对 LMili 而言是从零开始的能力，而 CE 是第一个真实用户。

## 二、设计原则

第一，开放必须走既有唯一入口，不新开旁门。任何新能力最终都要落到 `Mili.scheduler()` 体系与 `SchedulerGuard.admit` 准入上，插件不得持有区域线程、tick 队列或执行器的直接引用。第二，检查分两层。加载期做静态的、声明范围内的校验，目标是让跨 Paper、Bukkit、LMili 的同一个 jar 都能通过；运行期做动态的、属主归因与行为约束的校验，目标是挡住用未声明类、反射或字节码手段绕过加载期检查的行为。第三，失败语义统一为「立即拒绝、绝不排队」，因为调用方经常对提交结果做 future.join，排队就是死锁，这一条已在 docs/UNIFIED_SCHEDULER_API.md 第 207 至 208 行确立。第四，一切额度与拒绝都要可观测、可降级，沿用 ResourceQuota、SchedulerDomain 与 observability 快照的既有形状，避免出现无法排查的黑盒拒绝。第五，默认关闭、启用后行为可回归。渲染下发必须有独立开关；内容时间刻采用注册驱动，只有插件主动登记内容才会产生任务，没有任何内建登记时行为与今天完全一致，无需额外开关。

## 三、强化插件统一管理

### 3.1 主类声明与按范围检查

现状的痛点是「一份插件跑三个平台」缺少元数据支撑。Paper 与 Bukkit 只认 plugin.yml 的 main-class，LMili 的 lmili.json 目前不声明主类，因此无法判断哪些类属于插件的受控入口，也就无法在加载期做有意义的校验。设计是在 lmili.json 增加一个字段 `mainClass`，取值可以是单个全限定类名、类名数组，或者字面量 `all`。缺省行为是回退到 plugin.yml 的 main-class，即 `declared` 语义；显式写 `all` 即全量语义。类名数组的用途是声明多个入口（例如主类加上一个由平台反射调用的监听器），闭包计算从这些根出发做静态引用遍历。

两种语义的区别必须写进契约。声明具体主类时，LMili 在启用前只校验「声明的根及其静态引用闭包」：这些类必须存在、可链接、且其对 LMili 专有 API 的引用必须能在当前 lmili-api 中解析，任何缺失都在启用前以可读错误拒绝，而不是等到运行期抛 NoClassDefFoundError。不在闭包内的类允许继续存在于 jar 中，它们通常由 Paper/Bukkit 路径使用，LMili 不把它们当作受控入口。声明 `all` 时，LMili 对整个 jar 的全部类做同样校验，原生 LMili 插件必须使用这一档，因为它们会大量依赖 LMili 专有类型，若漏检就等于承认不受控代码可以进入调度域。

这个设计的价值在于同一份 jar 在三个平台上的行为差异只剩「LMili 是否执行受控校验与统一调度委托」。plugin.yml 与 lmili.json 并存，Paper 忽略 lmili.json，Bukkit 也忽略它，LMili 使用它但不会否定另一个描述文件。为了让声明可靠，`mainClass` 缺省时必须与 plugin.yml 的 main-class 一致，不一致时以 lmili.json 的声明为 LMili 侧校验起点，同时在日志中提示二者不同，避免服主误判。

### 3.2 运行时强化检查

只靠加载期检查是不够的，因为插件可以在运行期通过反射、动态代理、自定义类加载器或字节码库加载未声明的类，从而绕过作用域。运行时强化因此围绕「属主归因」展开，而不是试图禁止反射本身。核心机制是给每个 PluginRuntimeContext 绑定一个类作用域集合，作用域由加载期对声明的闭包计算得出；当一次调度提交被归因到某个插件时，`SchedulerGuard.admit` 在原有状态、名额与配额判断之外，增加一步校验：提交调用栈的发起类必须属于该属主的作用域。归属失败并不意味着一律拒绝——那会误伤合法的桥接与Lambda——而是降级处理，归入 anonymous 受限名额并计入违规，与 `SchedulerGuard` 现有的三类受限属主（未注册、system、anonymous）保持一致的处理哲学。

第二条运行时纪律针对线程与执行器。任何由插件类加载器加载、但不在声明作用域内的类，如果尝试创建线程、线程池或调度任务，都必须显式绑定属主（`SafeThread.create(Plugin, target, purpose)` 或 `UnifiedSchedulerAPI.forPlugin(id)`），否则一律拒绝并审计。第三条纪律针对字节码级注入：对声明为 `declared` 的插件，若运行期出现「非声明域类被加载并直连 `fun.bm.mili.lmili.api.internal` 或 `net.minecraft`**」的模式，计为严重违规；同一插件的违规累计达到 `-Dlmili.scope.degradeThreshold`（默认 8，`<=0` 只记账不降级）时，由 `PluginScopeRegistry.degradeIfThresholdReached` 把身份状态置为 OBSERVE，经 `PluginLifecycleBus.fireStatusChange` 广播，并用 i18n 向控制台与在线管理员一次性告警。OBSERVE 不会让 `canSchedule()` 转 false——调度守卫按当前状态实时推导调度域（`SchedulerGuard.effectiveDomain`），降级后的实际效果是进入低优先级、并发上限 4 且强制配额的观察域，资源占用被压住而功能仍可运行；操作员确认修复后用 `/pluginid enable` 恢复 ACTIVE。

需要明确的是，运行时检查的目标不是抓出「用了 LMili 不支持的 API」——那种情况编译期就会暴露——而是保证任何进入统一调度域的代码都能被归因到一个受控身份。归因失败即不可信，这正是 SchedulerGuard 唯一准入点存在的意义。

### 3.3 统一管理的落点

身份侧的主要改动集中在 `PluginIdentityBootstrap.resolveIdentity`（第 386 至 417 行）与 `handlePluginEnable`（第 125 至 258 行）：把校验时机从 enable 之后尽量前移，在注册前完成作用域计算与闭包校验，注册时写入 PluginRuntimeContext 的作用域集合。由于真正的类加载由 paper-server 的 `PaperPluginParent` 按 plugin.yml 的 main-class 触发（`paper-server/src/main/java/io/papermc/paper/plugin/provider/type/paper/PaperPluginParent.java` 第 169 行），要在加载期读取 jar 内的 lmili.json，需要在 paper-server 的 PluginProvider 或 Loader 层加一个 LMili 补丁，在类加载器构建时先行解析元数据；这是一处必须走 paperweight 补丁体系的改动，且必须用 `// Mili start/end` 标记，否则会在上游同步时被吞掉。命令侧复用 `PluginIdCommand`（`lmili-server/src/main/java/fun/bm/mili/command/PluginIdCommand.java`，子命令注册于第 70 至 77 行，别名 pld 在第 66 行）与 `I18nManager` 加属性文件的既有模式（`lmili-server/src/main/resources/i18n/zh_cn.properties` 第 8 至 87 行是 pluginid 键区）。冲突检测扩展点选在 `DefaultPluginIdentityManager` 的注册路径（第 59 至 105 行）与 `PluginLifecycleBus.fireConflict`（`lmili-api/src/main/java/fun/bm/mili/lmili/api/identity/PluginLifecycleBus.java` 第 149 至 154 行），后者已经是现成的冲突事件出口。

## 四、区块调度能力开放与隔离模型

### 4.1 对外开放的语义

插件目前只能以 Location 为单位做区域感知调度（`Scheduler.runAt`），或者使用需要自己计算 regionId 的内部类型 `PluginRegionTask`，后者显然不适合开放。设计是在 `fun.bm.mili.api` 下新增一个面向区块的调度门面，语义与 Location 版对齐，但参数是 World 与区块坐标，并支持可取消与同步两个变体：

```java
public interface BlockScheduler {
    void runAt(@NotNull World world, int chunkX, int chunkZ,
               @NotNull Consumer<BlockTaskContext> task);
    @NotNull CancellableTask runAtCancellable(@NotNull World world, int chunkX, int chunkZ,
                                              @NotNull Consumer<BlockTaskContext> task);
    <T> @NotNull BlockSyncTaskResult<T> runAtSync(@NotNull World world, int chunkX, int chunkZ,
                                                  @NotNull Supplier<T> task);
}
```

获取方式建议挂在既有入口上，即 `Mili.scheduler().forChunk(world, chunkX, chunkZ)` 返回一个轻量的句柄对象，句柄上提供上述方法与 `metrics()`。上下文 `BlockTaskContext` 只暴露世界、区块坐标与区域 id 等只读信息，不暴露 tick 队列或线程，也不允许任务体内挂起等待其他区域；确需跨区域访问时，必须走 `EntityTaskContext.awaitCrossRegion` 之类的既有挂起语义，由 LMili 负责搬运与唤醒。

实现链完全复用既有设施，不需要新的线程或队列。`PublicSchedulerAdapter.runAt`（第 66 行）已经负责把 Location 解析为区域坐标，`resolveRegionId(ServerLevel, Vec3)`（第 349 行）完成坐标到位移的换算，随后经 `PluginSchedulerBridge.submit`（第 103 行）进入 `SchedulerGuard.admit` 与属主记账，再由 `MiliSchedulerImpl.submitToRegionQueue`（第 522 行）投到 `RegionizedTaskQueue`。区块调度只是把 Location 换成区块坐标并复用这个链路，同时显式构造 `RegionTask.RegionContext`。`WorldScheduler` 的实现今天缺席，这次正好一并装配：世界未注册时返回 Noop，行为与 `Mili.scheduler()` 未就绪时静默丢弃的既有契约一致，调用方应以 `isSupported()` 判断可用性。

### 4.2 隔离与防滥用

「隔离线程」在这个模型里的含义不是给每个插件开线程，而是保证插件代码永远不运行在它不该在的线程上，并且它的任务不会因为实现不合理而拖垮宿主。具体手段有四层。其一是身份隔离：所有提交必须能被归因到一个已注册且状态允许的身份，归因不到就走 anonymous 名额并受限额约束，这一层已经在 `SchedulerGuard` 实现，区块调度沿用即可。其二是配额隔离：每个插件在 `SchedulerDomain` 里有并发上限，`ResourceQuota` 记录提交、完成、失败与取消，区块调度额外增加一个「每插件在途区块任务数」维度，超过即拒绝并记账，而不是静默排队。其三是坐标与生命周期隔离：调度前校验世界已注册、区块已加载，未加载的区块要么拒绝要么降级到全局车道，由 `BlockScheduler` 的实现决定并写入契约；任务体抛出的异常被隔离，单次失败不扩散，周期型内容任务单轮失败不终止整条链，这与 `BukkitSchedulerBridge` 的既有处理一致。其四是预算隔离：区块任务默认走同步约束的形状，带超时与看门狗；对可能批量提交的插件（例如扫描一片区域），提供每 tick 的提交预算，超出部分直接拒绝并提示改用分批或异步预处理。

防护的重点场景有四个。一是恶意刷区域任务，用海量小任务淹没 tick 队列，靠并发上限、在途上限与提交预算拦住。二是跨区阻塞死锁，插件在自己的任务里同步等待另一个区域的计算结果，靠「任务体内禁止再同步等待其他区域」的规则与 SyncTaskConstraints 的防嵌套机制拦住。三是越界读写，插件借区块调度拿到位置后在异步线程直接碰世界，靠「任务上下文只在区域线程有效、异步路径无区域上下文」的既有事实拦住，并在文档里明确要求。四是伪装属主，插件用反射把任务伪装成别的插件提交，靠调用栈属主归因与匿名降级拦住。

## 五、服务端渲染下发与预加载

### 5.1 能力定位

Nexus 已经提供了双向通道与区块预加载闭环，但渲染相关能力为零：线类型表里没有任何渲染或注册表条目，区块状态推送不带方块状态。实现把渲染下发做成 Nexus 的一条新分段，而不是改造原版协议。协议当前主版本 2、次版本 3，策略是 Exact Lock，次版本差异仍按同一帧布局解析（docs/nexus/PROTOCOL.md 第 5 至 14 行）。本次新增能力只增不减帧布局，因此以次版本递增落地为 2.3。

新增三条线类型，统一放在 0x70 至 0x7F 段。第一条是 REGISTRY_DELTA（0x70，S→C），即权威内容登记全量快照，字段为 `int revision | short count | (byte kind | utf id | utf displayName) * count`，kind 取 ContentKind 序号（0=BLOCK，1=ITEM，2=BLOCK_ENTITY）。第二条是 RENDER_PRELOAD（0x71，S→C），携带 `int revision | short count | (utf contentId) * count`，要求客户端提前准备这些内容的身份元数据。第三条是 RENDER_ACK（0x72，C→S），字段为 `byte status | int revision | utf message`，status 取 0=OK、1=FAILED、2=UNSUPPORTED。能力侧新增 `CapabilitySet.RENDER`（bit8）与 Token.RENDER，握手 serviceMask 相应扩展 bit7。区块预测继续复用已有的 CHUNK_POSITION 上行与 CHUNK_STATE_UPDATE 下行，资源包保持只发元数据的现状，避免把下载链路卷进来。

### 5.2 预存与预加载

实现把「预存与预加载」落在内容身份这一层，而不是区块网格摘要：RenderService 在握手成功且双方具备 RENDER 能力时，把 `Mili.contentRegistry()` 的全量条目作为一次 REGISTRY_DELTA 下发（revision 单调递增，客户端按版本覆盖），随后对其中 id 发一次 RENDER_PRELOAD，要求客户端提前准备身份元数据；客户端完成后回 RENDER_ACK。注册表在会话期间变化时可由 RenderService 主动再推一次。客户端镜像 `RenderContentIndex` 保存 kind/id/displayName，并对其它客户端 mod 暴露 `kindOf`/`isCustomItem` 查询；表整体替换后仍保留的 id 才继续视为已预加载。区块级三态机与 CHUNK_STATE_UPDATE 保持原样，本次不携带渲染摘要。整条链路的开关默认关闭（NexusConfig.renderEnabled=false），关闭时 RenderService 不发送任何帧、不影响其它 Nexus 服务；开启后由 RENDER 能力位协商，客户端未声明该位时服务端退化为不推送。

### 5.3 最低要求：jera 不再误识别 CE 物品

这里要区分「最低要求」与「完整能力」。完整能力依赖渲染预载管线，而误识别问题的根因是客户端缺少权威身份：CE 的自定义物品在客户端看来与普通绊线钩的判定特征重合，jera 的启发式因此误判。最低要求只需要第一条线类型把权威注册表下发出去，让客户端 mod 在做启发式之前先查询权威表，查到就以权威 id 为准，查不到才回退启发式。这条要求与渲染管线解耦，可以先交付、独立验收。契约层面要求：凡是向 LMili 登记自定义内容的插件，必须在登录期拿到注册表条目，且 id 唯一、稳定、跨重启不变；客户端 mod 侧的接入方式写进契约的 Nexus 章节。

## 六、新增内容原生嵌入与专有时间刻

### 6.1 内容登记

新增内容要「原生嵌入」，意思是自定义方块、物品与实体不再只是插件自己的内部对象，而是登记进 LMili 的内容注册表，从而获得统一调度、统一派发与统一可观测。设计一个内容登记入口，插件在启用后（或在 LMili 的身份注册完成后）注册内容处理器，声明内容类型、注册 id、是否参与 tick、tick 周期、单 tick 预算上限以及对应的方块或实体谓词。登记成功后，LMili 为该内容分配一个稳定的内容 id 与属主，后续所有对该内容的 tick 都由 LMili 派发，插件只提供回调。未登记的内容不享受任何专有时间刻，行为退回插件自行调度，且会被运行时检查标记为不受控。

### 6.2 专有时间刻

植物一类内容的特点是「低频、按位置、需要区域上下文」，为每株植物建实体或每刻全量扫描都不合理。设计是在区域 tick 体系里增加一种内容 tick 条目：每个已登记内容持有一个周期与一个位置索引，LMili 在每个区域 tick 处理时，只取该区域内到期的条目执行，执行前把区域上下文与内容 id 绑定，执行后记账到属主插件。挂载点建议紧挨 `RegionizedTaskQueue` 的 tick 任务队列（第 37 行的 createTickTaskQueue 与第 66 行的 queueTickTaskQueue 一带）新增内容条目表，或在 `MiliSchedulerImpl.submitToRegionQueue`（第 522 行）旁并列一个内容注册面；两者都需要 paperweight 补丁或与既有注册机制接线，实施时以不与 moonrise 的 regioniser 假设冲突为前提，这一点在历史问题里已经暴露过（插件任务拿不到区域上下文导致方块读取被拒）。

预算控制是硬要求。每个内容 tick 周期有单 tick 最大毫秒数与每区域最大条目数，超预算的条目顺延到下一轮并计数，连续超预算触发告警而不是一次性掐断。内容与区域解绑时（区块卸载、世界卸载）抛出对齐 EntityOrphanedException 语义的内容孤儿异常，插件按既有受检异常写法处理，即在回调里先取上下文再捕获。这样，「植物时间刻」既不会造成 mspt 峰值，也不会因为区块卸载留下悬挂条目。

### 6.3 CraftEngine 的位置

CraftEngine 在这套设计里是第一个真实集成方，而不是内核的一部分。CE 的自定义物品、方块与方块状态在适配层完成向 LMili 内容注册表的登记，其调度抽象层继续走 `Mili.scheduler()` 与 `UnifiedSchedulerAPI`，这也是此前审计得出的结论（必须设置 schedulerDelegation=LMILI_REQUIRED，并把 SchedulerAdapter 改到 LMili 调度）。渲染侧 CE 提供注册表条目，jera 的误识别修复随之生效。需要提前说明的取舍是：CE 的版本基线与 LMili 的 26.2 基线需要逐版本核对，历史上本机只验证过 26.9 与 26.11 的代际兼容，跨大版本的注册主链路必须真机验证，不能假定兼容。

## 七、运行时插件加载、冲突处置与 i18n

### 7.1 命令形态

用户描述的形态最终落成四个动词，全部挂在既有 `pluginid` 根命令下，参数名为已装载插件名或 plugins 目录下的实际文件名（含扩展名，原样匹配，不自动补 `.jar`；不是完整双段 id）。文件名按原样解析是为了不绕过服主专门改名或改后缀的定制文件。`/pluginid scan` 扫描 plugins 目录，逐个标注 `[loaded: name ENABLED/disabled]` 或 `[not loaded]` 并给出汇总，不加载类、不预注册。`/pluginid load <name>` 调用 Paper 的 `loadPlugin(File)` 完成真正的加载，但刻意不调用 `enablePlugin`，因此不触发 PluginEnableEvent、不注册身份、不分配调度，处于待命状态。`/pluginid run <name>` 才调用 `enablePlugin`，由 PluginEnableEvent 驱动 `PluginIdentityBootstrap` 完成身份注册、作用域绑定与冲突检测，随后才分配 SchedulerDomain 并允许提交任务，这正是用户所说「需要服主手动运行它」的那一步；已在运行的插件再次 run 只会得到 already_running 提示，此前运行的插件不受影响。`/pluginid reload <name>` 先 `disablePlugin` 再重新 `loadPlugin`，同样停在待命状态，需要再 run 才生效。

这里必须承认一个边界：Bukkit/Spigot 体系没有干净的主类级热替换，LMili 侧能做的是身份、上下文、调度句柄与登记内容的完整重建，主类实例的生命周期仍受 Paper 插件管理器约束；因此「reload 后业务状态完全如初」不是契约保证，帮助与 i18n 文案都写明了「仍需 run 才生效」。既有的 `/pluginid enable|disable <id>` 仍是身份状态操作（OBSERVE/ACTIVE 切换），与新的 run 分工不同，前者不改变 Bukkit 是否已启用。

### 7.2 冲突检测与处置

冲突的来源有三类：同 id 不同版本、互斥声明（一方声明 conflicts 包含另一方，或双方 provides 同一能力）、addon 的 parent 缺失或父插件未激活。检测点在 `DefaultPluginIdentityManager` 的注册路径，实际触发时机是 `/pluginid run` 调用 `enablePlugin` 后的事件驱动校验；`load` 只装载类，不做冲突判定。处置规则是「保留先运行者，禁用后进入者」：正在运行的插件保持不变，冲突 incoming 被置为 CONFLICT 并确保其调度域不可用，同时通过 `PluginLifecycleBus.fireConflict` 发出事件。聊天栏提示复用 i18n，新增键形如 `pluginid.conflict.chat`，中文文案为「插件 {0} 与插件 {1} 冲突，已自动禁用，请手动启用其中一项」，英文与其它语言按同一语义补齐，缺键回落 en_us。提示对象是有 `mili.admin.identity` 权限的在线玩家与控制台，避免对普通玩家刷屏。

冲突恢复不需要重启：服主手工停用任意一方后再 enable 另一方即可，冲突记录保留在 `getConflicts()` 供 `/pluginid conflicts` 查看。契约要强调一点，冲突并不等于崩溃，LMili 不会让冲突插件的执行中断正在运行的服务，只会让它停在可管理的非活跃状态。

## 八、改动落点汇总

按模块归纳落点，便于排期与评审。`lmili-api` 侧：`LmiliJsonLoader` 增加 mainClass 字段与 `Loaded` 承载（当前 Loaded 位于第 172 至 234 行）；新增 `BlockScheduler`、`BlockTaskContext`、内容登记 API 与内容 tick API；`Mili` 与 `Scheduler` 增加 forChunk 入口；版本号应随发布递增，当前中央坐标最新为 26.2-R0.2，新接口需体现在新版本中。`lmili-server` 侧：`PluginIdentityBootstrap` 的作用域计算与前置校验、`PluginRuntimeContext` 的作用域集合与属主归因校验、`SchedulerGuard` 的作用域维度、`PluginIdCommand` 新增 scan/load/run/reload 子命令、i18n 属性文件新增键、内容 tick 条目表与区域 tick 队列接线、Nexus 新线类型与会话处理、渲染注册表下发服务。`paper-server` 侧：PluginProvider 或 Loader 层的前置元数据读取补丁，必须走 paperweight 补丁导出并用 Mili 标记包裹。配置侧：渲染协作在 `NexusConfig` 增加 `render_enabled`（默认关闭）与 `render_preload_max_ids`，沿用 `NexusConfig.enabled=false` 与 `NetworkOptimizerConfig.enabled=false` 的既有先例；内容 tick 由 `ContentTickEngine` 注册驱动，无内建内容登记时零行为变化，因此不单设开关。

## 九、分阶段实施与验收

第一阶段交付契约与 schema：lmili.json 支持 mainClass，加载期闭包校验，运行时作用域与属主归因检查，`/pluginid` 的 scan/load/run/reload 与冲突 i18n。验收判据是同一个测试 jar 能在 Paper、Bukkit 与 LMili 上分别启动；故意放置缺失引用的类时，declared 插件若在声明闭包内则启用前报错，all 插件任意缺失都报错；越权提交与匿名提交被正确归类计数；冲突场景下聊天栏出现中文提示且既有插件不受影响。

第二阶段交付区块调度 API 与隔离。验收判据是插件能用世界与区块坐标提交任务并收到区域上下文；并发上限、在途上限、提交预算与看门狗按预期拒绝；拒绝路径不阻塞调用线程；`/pluginid tasks/status` 能看到区块任务的记账。

第三阶段交付渲染下发与注册表条目，优先打通「最低要求」：CE 自定义物品的权威 id 能下发到客户端，jera 不再误判为绊线钩。验收判据是未安装客户端 mod 时行为不变，安装后误判消失，协议次版本号与文档一致。

第四阶段交付内容 tick 与预算，接入 CE 与至少一个植物类内容样例。验收判据是 tick 期间无尖峰，超预算条目被顺延并计数，区块卸载不留悬挂条目，没有任何插件登记内容时行为与今天完全一致。

以上各阶段的实现都受同一条约约束：任何改动先在子仓库提交再导出补丁，`compileTestJava` 的既有失败（MiliCoordinatorTest 的 TestComponent 调用）与本次无关，不以此冒充回归；每个阶段结束时应能给出可复现的实测结论，而不是只有「已完成」的口头声明。
