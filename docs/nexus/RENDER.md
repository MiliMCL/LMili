# 内容注册表与渲染协作

## 目标

新增内容（CraftEngine 自定义物品、自定义方块等）在客户端缺少权威身份时，渲染类 mod 只能靠启发式把未知对象映射到原版，于是出现「自定义物品被识别成绊线钩」这类误判。本子系统把插件登记在 LMili 内容注册表中的条目下发给支持渲染协作的客户端 mod，让对方在做启发式之前先查询权威表；预加载请求用于让客户端提前准备这些内容的身份元数据，降低首次渲染开销。

整条链路默认关闭：`NexusConfig.enabled=false` 之外还有独立的 `render_enabled=false`。关闭时 RenderService 不发送任何帧、不注册任何监听，行为与未引入本子系统时一致；开启后仍需双方握手都声明 `CapabilitySet.RENDER`（bit8）才实际工作，客户端未声明时服务端退化为不推送。协议主版本不变，次版本由 2.2 增至 2.3。

## 线格式

三条消息的完整定义见 [PROTOCOL.md](PROTOCOL.md) 的线类型表：

| id | 名称 | 方向 | 负载 |
| --- | --- | --- | --- |
| 0x70 | REGISTRY_DELTA | S→C | `int revision | short count | (byte kind | utf id | utf displayName) * count` |
| 0x71 | RENDER_PRELOAD | S→C | `int revision | short count | (utf contentId) * count` |
| 0x72 | RENDER_ACK | C→S | `byte status | int revision | utf message` |

`kind` 取 `ContentKind` 序号：0=BLOCK，1=ITEM，2=BLOCK_ENTITY。`status` 取 0=OK、1=FAILED、2=UNSUPPORTED。`revision` 是每次下发的单调递增版本号，客户端按版本整体覆盖本地表并据此丢弃过期响应。字符串上限、大端序与校验规则沿用 WireIO 既有约定。

## 服务端

实现位于 `lmili-server/src/main/java/fun/bm/mili/nexus/render/`：`RenderMessages` 负责编解码，`RenderService` 负责时机与记账。握手成功且会话具备 RENDER 能力时，`RenderService.onHandshake` 从 `Mili.contentRegistry().entries()` 组装全量快照下发一次，随后对其中 id 发一次预加载请求（数量受 `render_preload_max_ids` 限制，默认 256）。运行期需要刷新时调用 `pushRegistry(session)` 即可，重复调用安全。入站 RENDER_ACK 必须携带已协商的 RENDER 能力位，否则回 `FORBIDDEN`；服务关闭或模块开关关闭时同样拒绝。

出站背压导致发送失败时只记日志并放弃本次，不回滚注册表（注册表是事实来源，下次推送会再次覆盖）；会话结束清理该玩家的版本诊断记录。`/nexusdiag` 输出中可见 `render[pushes=… preloads=… ackOk=… ackFailed=… ackUnsupported=…]`。

## 客户端

镜像工程 `nexus-client` 中有逐字段一致的 `fun.bm.mili.nexus.render.RenderMessages`，以及面向其它客户端 mod 的查询入口 `fun.bm.mili.nexus.client.RenderContentIndex`（单例）：

- `applyDelta(RegistryDelta)`：用服务端全量快照替换本地表，返回条目数；
- `markPreloaded(RenderPreload)`：登记预加载就绪的 id，返回不在当前表内的 id 数；
- `kindOf(String id)`：返回 `BLOCK`/`ITEM`/`BLOCK_ENTITY` 之一或空；
- `isCustomItem(String id)`：是否为服务端声明的自定义物品；
- `entries()`、`size()`、`revision()`、`clear()`。

`NexusClientMod` 收到 REGISTRY_DELTA 时替换本地表，收到 RENDER_PRELOAD 时登记 id 并回 RENDER_ACK（有未知 id 时回 FAILED 并附数量）。返回空表示服务端未声明该 id，调用方应回退到自己的既有逻辑，不得把「未声明」解释成任何具体种类。jera/玉 一类的渲染 mod 只需在启发式前调用 `kindOf`/`isCustomItem`，即可避免把 CE 自定义物品误判为绊线钩。

## 插件接入

服务端插件侧只需正常使用 `Mili.contentRegistry().register(descriptor)` 登记内容：属主必须是可调度身份，内容 tick 模板另经 `Scheduler.contentTicking()` 注册。登记表内容会在握手时自动下发，无需插件自己发 Nexus 帧。注意条目随插件卸载被清理，并因此可能触发下一次推送时版本变化。

## 验证状态

服务端 `:lmili-server:compileJava` 与新增 `RenderMessagesTest`（6 用例）、`PluginSchedulerBridgeAdmissionTest`（4 用例）已通过；客户端 `compileJava` 与全部单元测试（含协议常量镜像断言）已通过。真实 26.2 联机下的渲染下发与 jera 误判消除尚未实测，需在部署客户端 mod 后按 PROTOCOL.md 抓取 REGISTRY_DELTA 与 RENDER_ACK 验证。
