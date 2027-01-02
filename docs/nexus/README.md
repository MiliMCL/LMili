# Nexus 文档索引

Nexus 是 LMili 26.2 内置的服务端—客户端协同模块：自定义负载频道 `lmili:nexus`、协议主/次版本 2.3、Exact Protocol Lock（锁定主版本），包含共享计算服务、区块需求预测与保守预取、媒体播放控制、客户端事件、结构化通知、资源包协同、通用透传与内容注册表/渲染协作九个子系统，默认关闭，由统一协调器装配。渲染协作由 `render_enabled` 单独控制，同样默认关闭。

| 文档 | 内容 |
| --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 分层、接线点、生命周期、线程模型、信任边界 |
| [PROTOCOL.md](PROTOCOL.md) | 帧布局、线类型、编码约定、握手与能力协商、大小上限 |
| [SECURITY.md](SECURITY.md) | 威胁模型、默认拒绝、资源耗尽防护、异常隔离 |
| [COMPUTE.md](COMPUTE.md) | 白名单任务、缓存键五元组、TTL/LRU/单飞/背压/看门狗 |
| [CHUNK_INTELLIGENCE.md](CHUNK_INTELLIGENCE.md) | 三态追踪、预测算法、moonrise 异步预取、节流与清理 |
| [RENDER.md](RENDER.md) | 内容注册表下发、渲染预加载、客户端 RenderContentIndex、默认关闭策略 |
| [MEDIA.md](MEDIA.md) | 作用域广播、轨道状态机、缺失资源反馈、线格式 |
| [PLUGIN_API.md](PLUGIN_API.md) | 面向 LMili 插件的 Java API（lmili-api 契约、子门面、线程模型） |
| [BUILD_AND_TEST.md](BUILD_AND_TEST.md) | 构建环境、测试栈、离线验证结果、已知限制 |

## 现状速览

服务端模块已实现并接线；纯 Java 部分经过离线编译与单元测试（服务端 14 个测试类 / 125 用例、客户端 3 containers / 16 用例，全部通过）。服务端全部源已由 GitHub Actions 的 `Mili CI` 以真实 paperweight 环境随 `createPaperclipJar` 完整编译通过。客户端工程可用 `gradlew -p nexus-client build` 独立构建，其 Fabric 26.2 Mod 已在真实 26.2 客户端完成加载与初始化验证（日志出现 `[Nexus] client mod initialized`），并在本地 paperclip 服务端完成端到端联机：HELLO→WELCOME 握手（能力掩码 0xf）、共享计算请求/结果闭环（含缓存命中）、区块订阅与状态帧处理（回执 ACK）、媒体缺失资源反馈、客户端自适应位置上报（CHUNK_POSITION，移动 10 tick / 静止 30 tick）驱动的惰性/积极双档预取（`/nexusdiag` 可见 positionReports/prefetches/warmups/generatedCallbacks），以及客户端本地加载完成后回执 CHUNK_ACK 的 REQUESTED→GENERATED→ACKED 三态闭环（实测 acks>0、acked 计数增长）；客户端另有每 100 tick 的空负载 PING 心跳。期间修复了 ChunkPos 与 ChunkKey 位序不一致导致 generated 恒为 0 的缺陷并补了回归断言；新构建 jar 部署后另取得心跳 pings=68 与 GENERATED→ACKED 时延 ackDelayAvg=52ms / ackDelayMax=98ms 的真实样本（`/nexusdiag`），服务端单测 14 类/125 用例与 `:lmili-server:createPaperclipJar` 也已在本地 Gradle 跑通。客户端 Mod 已按「普通玩家无需也无法据此诊断」移除诊断类聊天栏/HUD 输出与逐事件 INFO 日志，仅保留低频告警与 debug 细节（插件通过 notify API 主动下发的通知按设计渲染）；音频真实发声已部分接线（PLAY/STOP 走原版 SoundEngine），暂停/恢复/音量/循环/跳转未实现，也不伪造。多人预取效果未验证。客户端实现与限制详见 `../../nexus-client/README.md`。

## 快速入口

- 诊断命令：`/nexusdiag`（权限 `mili.admin.nexus`，只读）。
- 配置：`fun.bm.mili.config.modules.nexus.NexusConfig`，默认 `enabled=false`。
- 客户端协议镜像：`nexus-client/src/main/java/fun/bm/mili/nexus/`。
