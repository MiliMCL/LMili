# Nexus 架构

Nexus 是 LMili 26.2 内置的服务端—客户端协同模块。它不是 Paper/Folia 插件，而是随服务端核心一起编译、由统一协调器装配的原生组件：所有状态、白名单任务、缓存与媒体会话都在服务端权威一侧，客户端只发送请求与呈现结果。整个模块不使用 Bukkit 调度器，定时与异步工作全部走 `HubTaskScheduler`。

## 勘察结论

实现前对仓库做了三项定向勘察，结论已固化进设计与本文档：其一，仓库不存在名为 `misc` 的自定义协议，`misc` 只是配置目录名与工具包 `fun.bm.mili.utils.misc` 的包名，因此 Nexus 没有可复用的既有协议层，频道与帧格式均为新定义。其二，现有 Leaves 的 `UniversalCodec`/`Recorder` 是通用字节缓冲工具，不承担客户端协同语义，强行复用会把协议职责带入无关核心，故不复用；Nexus 只复用原版 `custom_payload` 通道；由于 26.2 官方 `custom_payload` 类型表不含可用通用载体，Nexus 定义了自有载体 `NexusPayload` 并通过核心补丁与 Fabric registry 各补一次类型登记（详见 PROTOCOL.md）。其三，服务端没有统一 admin 角色：admin 相关权限是命令级节点（如 `mili.admin.*`，默认授予 OP），`ControlCommand` 使用 `minecraft.command.op`；Nexus 的诊断命令沿用同一模式（`mili.admin.nexus`），且该权限只控制诊断读取，绝不映射给客户端、不参与任何信任判定。

## 分层

| 包 | 职责 | 代表类 |
| --- | --- | --- |
| `fun.bm.mili.nexus.protocol` | 线格式权威：帧编解码、分片重组、限流原语、握手与能力集合 | `NexusFramer`、`WireType`、`CapabilitySet`、`TokenBucket`、`HandshakeMessages` |
| `fun.bm.mili.nexus.server` | 传输与会话：入站接管、出站封帧、生命周期、指标、诊断命令 | `NexusTransport`、`NexusManager`、`NexusSession`、`NexusComponent`、`NexusMetrics` |
| `fun.bm.mili.nexus.compute` | 共享计算服务：任务注册、缓存、单飞、背压、看门狗 | `ComputeEngine`、`ComputeTaskRegistry`、`TtlLruCache`、`HubComputeRunner` |
| `fun.bm.mili.nexus.chunk` | 区块需求预测与保守预取、三态追踪 | `NexusChunkIntelligence`、`ChunkPredictor`、`ChunkStateTracker` |
| `fun.bm.mili.nexus.media` | 媒体播放控制状态机与作用域广播 | `MediaService`、`MediaSessionState`、`MediaScope` |
| `fun.bm.mili.nexus.event` | 客户端事件通道：入站解析与处理器派发 | `EventService`、`EventMessages` |
| `fun.bm.mili.nexus.notify` | 结构化通知下发（单播/广播） | `NotifyService`、`NotifyMessages` |
| `fun.bm.mili.nexus.resourcepack` | 资源包描述符下发、进度/结果回执与回调 | `ResourcePackService`、`ResourcePackMessages` |
| `fun.bm.mili.nexus.passthrough` | 插件自定义双向字节通道 | `PassthroughService`、`PassthroughMessages` |
| `fun.bm.mili.nexus.api` | 插件侧 Java API 实现（适配 lmili-api 契约） | `NexusApiImpl` |
| `fun.bm.mili.config.modules.nexus` | 配置声明与范围校验 | `NexusConfig` |

客户端侧工程 `nexus-client/` 是上述协议的 Fabric 26.2 实现：纯 Java 协议镜像与服务端共享同一套线格式常量与消息布局，MC 交互层（payload 类型注册、HELLO 发送、WELCOME/ERROR 聊天栏反馈）已接线并在真实 26.2 客户端中完成加载验证，详见 `nexus-client/README.md`。26.2 官方客户端 jar 本身即 Mojang 可读名（mojmap），无需 Yarn/intermediary 映射，此前"映射不可用导致无法构建"的判断已被证伪并废弃。

## 接线点

模块的激活不依赖任何外部插件，以下接入点均已落地并静态核对：

| 位置 | 作用 |
| --- | --- |
| `lmili-server/src/minecraft/java/net/minecraft/server/network/ServerGamePacketListenerImpl.java`（`handleCustomPayload`） | 在 `super` 调用前拦截 `NexusPayload` 且频道为 `lmili:nexus` 的包，交给 `NexusTransport.handleInbound`，其余 fall through Paper |
| `lmili-server/src/minecraft/java/net/minecraft/network/protocol/common/custom/CustomPacketPayload.java`（`codec(fallback, types)`） | 把 `NexusPayload.TYPE/CODEC` 合入返回的类型表，使官方 `custom_payload` 包能携带 Nexus 帧（未登记时字节会被官方 FallbackProvider 丢弃） |
| `lmili-server/src/main/java/fun/bm/mili/lmili/thread/regiontick/EntityTickDispatcher.java`（Layer 4c） | 在区域 tick 内调用 `NexusChunkIntelligenceHooks`，驱动需求预测与状态推送 |
| `fun.bm.mili.lmili.coordinator.BuiltInComponents`（`registerNexus`） | 把 `NexusComponent` 注册进协调器，声明 `tasks` 依赖 |
| `fun.bm.mili.lmili.commands.CommandRegister` | 注册只读诊断命令 `/nexusdiag`（失败仅告警，不阻断启动） |

配置由 `ConfigsInstance` 扫描 `fun.bm.mili.config.modules` 下的 `@ConfigClassInfo(category = FUNCTION, name = "nexus")` 自动装载；模块默认 `enabled=false`，开启需显式配置。

## 生命周期

`NexusComponent.id()` 为 `nexus`，`requires()` 声明 `tasks`（`HubTaskScheduler`），`provides()` 暴露 `CAP_NEXUS`。协调器校验依赖后调用 `onStart(CoordinatorContext)`：组件取得调度器、调用 `NexusManager.start(tasks)`，随后把管理器实例 `provide` 给协调器；停止时被依赖者后停，`onStop` 调用 `shutdown()` 并吞掉异常转为告警。配置关闭时 `start` 直接返回，组件安装但不运行，`healthDetail()` 如实区分 running 与 disabled/stopped。

## 插件侧 API

服务端在 `NexusManager.start()` 时装配 `fun.bm.mili.nexus.api.NexusApiImpl`，并通过 `lmili-api` 的 `fun.bm.mili.lmili.api.nexus.Nexus.get()` 暴露；停止时卸载。插件只依赖 `io.github.xucy10:lmili-api`，不需要 Minecraft/Folia 类型也不需要自带客户端 Mod。能力未协商或会话不存在时返回失败枚举/`false`，不抛异常到插件。契约细节见 [PLUGIN_API.md](PLUGIN_API.md)。

## 线程模型

入站帧从网络线程进入（NMS 钩子）；出站可从任意线程调用，逐帧发送前用会话自带的字节桶限流。区块预测在区域 tick 线程执行，只操作线程安全的追踪器与并发容器，并捕获 `Throwable` 记警告而不影响区域 tick。计算任务与超时看门狗提交到 `HubTaskScheduler`，结果经同步块回写缓存。会话清理由 `PlayerQuitEvent`（MONITOR 优先级）负责，周期性 reap 仅按连接状态兜底（玩家死亡 respawn 期间不得关闭会话）。

## 信任边界

服务端是唯一的权威：客户端请求一律先过握手与能力校验，再按白名单路由；任何解析异常都被隔离在协议层，不外溢到网络线程或区域 tick。详细规则见 `SECURITY.md`；线格式见 `PROTOCOL.md`；各子系统细节见 `COMPUTE.md`、`CHUNK_INTELLIGENCE.md`、`MEDIA.md`。
