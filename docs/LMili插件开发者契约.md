# LMili 插件开发者契约

本契约面向在 LMili 上运行或希望同一份产物同时覆盖 Paper、Bukkit 与 LMili 的插件开发者，规定元数据声明、加载期校验、运行时义务、调度与内容能力的使用方式，以及生命周期与冲突处置的对外行为。契约中的字段名、状态名与命令名均以当前源码为准；若文档与代码不一致，一律以代码为准，并应把文档错误当作缺陷反馈。设计背景见《LMili插件统一管理与开放能力设计》，本契约只写开发者需要遵守和依赖的部分。

## 一、适用范围与版本

本契约随 `io.github.xucy10:lmili-api` 的后续版本生效。当前中央坐标最新为 26.2-R0.2，包含完整调度面；本文所述的新字段与新接口会在后续版本中提供，引入时会提升版本号并在 CHANGELOG 中标注。开发者在 build 中应引用完整版 API 作为 provided 依赖，并注意早期 R0.1 是精简版，缺少 UnifiedSchedulerAPI、CancellableTask 与 SyncTask 系列，引用不存在的类型不会在编译期报错、而会在运行期 NoClassDefFoundError，这是历史教训，取依赖时请用最新版本。插件产物的 JAR 根部必须同时包含 plugin.yml 与 lmili.json，plugin.yml 声明 `mili-supported: true`，lmili.json 的 id 必须严格小写且全局唯一，schedulerDelegation 设为 LMILI_REQUIRED；这些是硬性门槛，缺失或不合规则 LMili 会拒绝注册。

## 二、一份产物，三个平台

目标是同一份插件 jar 可以分别运行在 Paper、Bukkit 与 LMili 上，而不是要求它同时运行。Paper 与 Bukkit 只读取 plugin.yml，对 lmili.json 视而不见；LMili 才会使用 lmili.json 做受控校验与统一调度委托。因此开发者的义务是保证两个描述文件互相一致：plugin.yml 的 main-class 与 lmili.json 的 mainClass 声明指向同一个入口，功能代码不需要为不同平台分支。若确实存在平台专属代码，正确做法是通过反射按需调用，而不是在 LMili 侧放一个不受控的旁路。

lmili.json 在既有 id、name、version、publisher、type、parent、dependencies、permissions、trust、resourcePack 等字段之上，新增 `mainClass` 字段。取值有三种形态：单个全限定类名、类名数组，或者字面量 `all`。未声明时回退到 plugin.yml 的 main-class，并按「声明闭包」语义处理。声明 `all` 表示对整个 jar 的全部类做校验，这是原生 LMili 插件唯一允许的档位，因为它们大量依赖 LMili 专有类型，任何漏检都等于放行不受控代码进入调度域。典型的 lmili.json 形态如下：

```json
{
  "id": "xucy.example",
  "name": "Example",
  "version": "1.0.0",
  "publisher": "xucy",
  "schedulerDelegation": "LMILI_REQUIRED",
  "mainClass": "all"
}
```

跨纸服运行但依赖少量 LMili 专有能力的插件则写成具体类名，例如 `"mainClass": "com.example.MyPlugin"`，此时只有该类及其静态引用闭包会被 LMili 在启用前校验；jar 其余类依然可以服务 Paper/Bukkit 路径，但不会被 LMili 视为受控入口。若入口有多个（主类加监听器），用数组声明全部根节点。字段缺省值与宽容策略沿用解析器的既有风格：未声明按回退处理，畸形输入不抛异常而是退回默认或拒绝注册，具体以 `LmiliJsonLoader.parse` 的实现为准。

## 三、加载期校验与运行时义务

加载期校验解决的是「不要在运行期炸」。声明闭包内的所有类必须存在、可链接，对 LMili 专有 API 的引用必须能在当前 lmili-api 中解析；校验失败会在启用前给出可读错误并阻止注册，而不是等到某个异步任务里抛 NoClassDefFoundError。原生 LMili 插件因为声明 `all`，任何类的缺失都会导致校验失败。开发者应当把这一点当作好事：它把线上事故提前到部署时刻。

运行期义务解决的是「不要用未声明的类绕过统一管理」。LMili 给每个插件绑定一个类作用域，作用域由加载期的声明计算得出。凡进入统一调度的提交都必须能被归因到一个已注册且状态允许的身份；如果一次提交的发起类不在该身份的作用域内，这次提交不会被当作正常任务记账，而是降级到受限名额并计入违规。由此推出几条明确义务：不得自建线程、线程池或 ScheduledExecutorService，唯一合法入口是调度体系与受管线程 API；不得用反射或自定义类加载器把任务伪装成其它插件提交；不得让作用域之外的类直连 LMili 内部包或 NMS；发现自身实现误伤时，应先修正归属（显式绑定属主或使用正确的入口）而不是要求放宽策略。违规累计达到 `-Dlmili.scope.degradeThreshold`（默认 8，设为 0 或负数即只记账不降级）时，LMili 会把该插件身份降为 OBSERVE，向生命周期总线发出状态变更事件，并通过 i18n 一次性告警控制台与有管理权限的在线玩家。OBSERVE 不是「停止运行」，更不是惩罚性断供：调度守卫按当前状态实时推导调度域，降级后该插件的提交进入低优先级、并发上限 4 的受限观察域，资源占用被压住但功能仍可运行，操作员确认修复后用 `/pluginid enable` 即可回到 ACTIVE。安全策略可用 `-Dlmili.security.policy=permissive` 降为仅审计，但这是排查手段，不是开发依赖。

## 四、统一调度使用规则

所有任务都必须经过 `Mili.scheduler()` 与 UnifiedSchedulerAPI 体系提交，禁止把工作放进自建线程。LMili 在服务端加载任何插件之前就完成统一调度器与公共调度 API 的引导，因此插件在 onEnable 里可以直接提交任务，不需要 `isSupported()` 试探或轮询等待；该探测仅用于非标准启动路径的防御性判断。要记住的是：一旦公共 API 未注册，`Mili.scheduler()` 会退回 Noop 并静默丢弃任务，所以不要靠捕获异常来判断可用性。同步任务要遵守 SyncTaskConstraints：短超时、不嵌套、不做 IO、不跨区访问；被拒绝的提交会立即抛 SecurityException，LMili 绝不排队，所以调用方不要假设提交一定成功，也不要在提交后无条件 join 一个可能已被拒绝的句柄。周期任务必须自重排，即本轮结束后才排下一轮，不允许单轮超时被叠加成并发。

区块调度是本次开放的新能力，语义与 Location 级调度一致，参数为世界与区块坐标。插件通过 `Mili.scheduler().forChunk(world, chunkX, chunkZ)` 获取句柄，任务在目标区块所属区域的 tick 上下文执行，可以直接读写世界。契约要求：只在句柄给出的区域内操作；任务体内不得同步等待其他区域的结果，确需跨区域时使用既有的挂起语义；任务抛出的异常会被隔离，单次失败不影响其它任务，但重复失败会计入失败配额；接受并发上限、在途上限与提交预算的约束，超出即被拒绝，拒绝是正常返回而不是异常日志噪音。世界未注册或区块未加载时的行为由实现定义并在此保持稳定，调用方应以 `isSupported()` 判断，不要把 Noop 静默当成执行成功。

## 五、内容嵌入与专有时间刻

自定义方块、物品与实体若需要享受 LMili 的专有调度与派发，必须登记进 LMili 的内容注册表，未登记的内容没有专有时间刻，也不受统一记账保护。登记时声明内容类型、稳定唯一的注册 id、是否参与 tick、tick 周期、单 tick 预算上限与匹配谓词；注册成功后由 LMili 负责把到期的条目派发到对应区域执行，插件只提供回调。内容 id 一旦发布即视为对外契约的一部分，不允许在版本升级中随意变更语义或命名空间，否则客户端缓存与注册表下发都会失配。内容条目会因区块卸载或世界卸载变为孤儿，回调必须先取上下文再处理，异常按受检异常的既有写法捕获。超预算条目会被顺延并计数，插件不应依赖「每周期必然执行」的假设，而应设计成幂等的状态推进。CraftEngine 是这一能力的首个集成方，其自定义物品的注册 id 与渲染条目必须与 CE 内容包一致。

## 六、Nexus 与渲染协作

Nexus 是可选参与的能力，参与前必须遵守协议约定。服务端与客户端的协议版本采用 Exact Lock，主版本不等即拒绝连接，次版本差异按同一帧布局解析；插件不得假设未知线类型会被兼容。协议 2.3 新增三条渲染协作用线类型：REGISTRY_DELTA（0x70，S→C，权威内容登记全量快照）、RENDER_PRELOAD（0x71，S→C，预加载请求）、RENDER_ACK（0x72，C→S，预加载回执），能力位为 CapabilitySet.RENDER（bit8）。该链路默认关闭，只有在服务端配置 render_enabled=true 且双方握手声明 RENDER 时才会发生。

参与渲染协作的最低要求只有一条：凡是向 LMili 登记的自定义内容，必须在登录后的 REGISTRY_DELTA 中携带权威命名空间 id 与 kind，使客户端 mod（含 jera，即「玉」）在做启发式识别前先查询权威表，从而不再把 CraftEngine 自定义物品误判为绊线钩。客户端侧的查询入口是 `fun.bm.mili.nexus.client.RenderContentIndex`：`kindOf(id)` 返回 BLOCK/ITEM/BLOCK_ENTITY 之一或空，`isCustomItem(id)` 直接给出是否为自定义物品；返回空表示服务端未声明，此时调用方应回退到自己的既有逻辑，不得把「未声明」解释成任何具体种类。RENDER_PRELOAD 目前携带的是身份元数据就绪请求，客户端完成后回 ACK；后续若扩展真实模型/纹理预载，客户端不得因提示数据异常而崩溃或泄漏状态。资源包仍只承载元数据，插件不应通过 Nexus 传输大体量二进制。

## 七、生命周期、运行时加载与冲突

插件身份的状态机沿用现状：DISCOVERED、LOADING、ACTIVE、OBSERVE、CONFLICT、DISABLED、UNLOADED、FAILED，其中只有 ACTIVE 与 OBSERVE 允许提交调度。运维侧的命令全部位于 `pluginid`（别名 pld）之下，参数名为已装载插件名，或 plugins 目录下的实际文件名；文件名按原样解析，大小写不敏感但不会自动补 `.jar` 后缀，因为目录里可能存在服主专门改名或改后缀的文件，要加载标准 jar 就显式输入带扩展名的名字。`scan` 扫描插件目录并标注每个文件是已加载还是未加载，不加载类、不预注册；`load <name>` 执行 Paper 的插件加载，但刻意不启用，因此不触发 PluginEnableEvent、不注册身份、不分配调度，处于待命状态；`run <name>` 才真正启用插件，由 PluginEnableEvent 驱动身份注册、作用域绑定与冲突检测，随后分配调度域并允许运行，这正是「手动让它跑起来」的那一步，已在运行的插件再次 run 不会重复初始化；`reload <name>` 先禁用再重新从磁盘载入，同样停在待命状态，需要再 run 才生效。既有的 `enable|disable <id>` 是身份状态操作，与 run 分工不同。需要理解一个边界：Paper 系本身没有干净的主类级热替换，LMili 能重建的是身份、上下文、句柄与登记内容，主类实例仍受插件管理器约束，因此「reload 后业务状态完全如初」不是契约保证。

冲突可能被自动处置。当新加载或新启用的插件与既有插件在 id、版本、互斥声明或 provides 能力上冲突时，LMili 保持正在运行的一方不变，把后进入的一方置为 CONFLICT 并禁用，然后通过 i18n 消息通知有管理权限的在线玩家与控制台。中文文案为「插件 {0} 与插件 {1} 冲突，已自动禁用，请手动启用其中一项」，各语言版本语义一致、缺键回落英文。冲突不是崩溃，恢复也不需要重启：停用任意一方后再 enable 另一方即可。插件自身的可选互斥与能力声明应写入 lmili.json 的 conflicts 与 provides 字段，未声明时 LMili 只能按 id 与版本判断。

## 八、可观测与排查

每个插件在运行时都有 ResourceQuota 与 observability 快照，`/pluginid tasks` 与 `/pluginid status` 提供实时数字，`/pluginid conflicts` 列出历史冲突。开发调试时应先看 status 输出的 status、lifecycle、permission、scheduler_domain 与 resource quota 几段，再看 scheduler guard 的全局计数。遇到提交被拒时，按顺序核对身份是否 ACTIVE、SchedulerDomain 的 acceptsSubmissions、并发与在途是否超限、调用栈属主能否归因、发起类是否在声明显式作用域内。区块任务还应额外核对世界注册与区块加载状态。所有拒绝都保证立即返回，不会挂起调用线程，因此看到 rejection 时不必怀疑死锁，先查原因再重试，且重试必须带退避或由周期任务自重排。

## 九、交付前自查

开发者在交付前应确认：JAR 根部同时有 plugin.yml 与 lmili.json；id 合法唯一；schedulerDelegation 为 LMILI_REQUIRED；mainClass 声明与 plugin.yml 一致，且选择 declared 还是 all 符合自身性质；没有任何形式的自建线程与 Thread.sleep 延迟；周期任务采用自重排；所有异步回调不触碰世界与 Bukkit 状态；区块任务不越区、不嵌套等待；登记内容拥有稳定 id 并处理了孤儿与超预算；冲突声明完整。真机验证至少覆盖启动注册日志出现 ACTIVE、`/pld status` 显示正确的调度域与计数、`/stop` 干净收尾无残留线程，以及在Paper 上用同一 jar 启动一次以证明跨平台目标成立。任何无法验证的项目应在发布说明中如实标注，不要用「应该没问题」代替证据。
