# Nexus 文档索引

Nexus 是 LMili 26.2 内置的服务端—客户端协同模块：自定义负载频道 `lmili:nexus`、协议主/次版本 2.0、Exact Protocol Lock（锁定主版本），包含共享计算服务、区块需求预测与保守预取、媒体播放控制三个子系统，默认关闭，由统一协调器装配。

| 文档 | 内容 |
| --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 分层、接线点、生命周期、线程模型、信任边界 |
| [PROTOCOL.md](PROTOCOL.md) | 帧布局、线类型、编码约定、握手与能力协商、大小上限 |
| [SECURITY.md](SECURITY.md) | 威胁模型、默认拒绝、资源耗尽防护、异常隔离 |
| [COMPUTE.md](COMPUTE.md) | 白名单任务、缓存键五元组、TTL/LRU/单飞/背压/看门狗 |
| [CHUNK_INTELLIGENCE.md](CHUNK_INTELLIGENCE.md) | 三态追踪、预测算法、moonrise 异步预取、节流与清理 |
| [MEDIA.md](MEDIA.md) | 作用域广播、轨道状态机、缺失资源反馈、线格式 |
| [BUILD_AND_TEST.md](BUILD_AND_TEST.md) | 构建环境、测试栈、离线验证结果、已知限制 |

## 现状速览

服务端模块已实现并接线；纯 Java 部分经过离线编译与单元测试（服务端 14 containers / 109 用例、客户端 3 containers / 13 用例，全部通过）。服务端全部源已由 GitHub Actions 的 `Mili CI` 以真实 paperweight 环境随 `createPaperclipJar` 完整编译通过。客户端工程可用 `gradlew -p nexus-client build` 独立构建，其 Fabric 26.2 Mod 已在真实 26.2 客户端完成加载与初始化验证（日志出现 `[Nexus] client mod initialized`）；并已在本地 paperclip 服务端完成端到端握手（HELLO→WELCOME，能力掩码 0xf）；区块/计算结果渲染与媒体播放仍未接线。客户端实现与限制详见 `../../nexus-client/README.md`。

## 快速入口

- 诊断命令：`/nexusdiag`（权限 `mili.admin.nexus`，只读）。
- 配置：`fun.bm.mili.config.modules.nexus.NexusConfig`，默认 `enabled=false`。
- 客户端协议镜像：`nexus-client/src/main/java/fun/bm/mili/nexus/`。
