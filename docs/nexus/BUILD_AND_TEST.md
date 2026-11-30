# Nexus 构建与测试

## 范围与硬性限制

任务原约束为不启动客户端/服务器做联机验证；后经任务方明确要求「必须看见 Fabric 26.2 mod 可加载」，已实际启动真实 26.2 Fabric 客户端验证 Mod 加载与初始化。仍未执行的：完整 LMili 服务端构建与部署、客户端与服务端的联机握手。其余工作以静态检查、单元测试、协议测试与离线编译验证为主。

## 构建环境

| 项 | 值 |
| --- | --- |
| JDK | 25（release 25；本地离线验证使用 Temurin 25.0.5.1+2） |
| Gradle | 仓库自带 wrapper 9.4.1 |
| 核心构建 | paperweight / hyacinthusweight，MC 26.2 |

lmili-server 的测试依赖为 JUnit Jupiter/Platform/Suite 6.0.3、Mockito 5.22.0、Hamcrest 2.2，`tasks.test` 使用 `useJUnitPlatform`；测试任务沿用仓库约定：包含 `**/*Test.class` 与 `**/*TestSuite.class`、`forkEvery = 1`、`excludeTags("Slow")`，且 `check` 依赖 `scanJarForBadCalls`。Nexus 新增测试均为 `*Test`，会被自动纳入。

## 本轮实际执行的验证

由于本机配置较低且仓库约定不在本地执行 Gradle，本次采用离线方式验证可脱离 MC 运行时的部分：用 Temurin JDK 25 的 `javac` 编译 `nexus` 下全部纯 Java 主源与测试源，再用 JUnit Platform Launcher 运行。

| 目标 | 结果 |
| --- | --- |
| 服务端 Nexus 纯 Java 主源 + 12 个测试类 | 编译通过；14 containers、109 tests found/started/successful、0 failed |
| 客户端工程纯 Java 协议核心 + payload/协议测试 | 编译通过；3 containers、13 tests found/started/successful、0 failed |
| 客户端 Gradle 构建（`gradlew -p nexus-client build`，JDK 25） | **成功**；产出 `lmili-nexus-client-26.2-R0.1.jar`（含 `fabric.mod.json` 与全部主源类） |
| 真实 26.2 Fabric 客户端加载（XMCL 实例 `26.2-fabric0.20.1`） | **成功**：Loader 列出的 119 个 mod 含 `lmili-nexus 26.2-R0.1`；游戏进入运行状态并输出 `[Nexus] client mod initialized (protocol 2.0, channel lmili:nexus)`，实例 `logs/nexus-client-boot.log` 写入启动标记 |
| 端到端联机握手（本地 paperclip 服务端 + 本 Mod） | **成功**：服务端 `nexus.enabled=true` 后组件 ready；进服发送 HELLO→收到 WELCOME，能力掩码 0xf，服务端版本 `lmili-nexus/26.2-R0.1`；首轮暴露客户端未封帧缺陷（bad magic），修复后复测无错误 |

两个临时验证目录（含 stub 与 runner）在验证完成后已删除，未留在工作区。协议测试覆盖帧编解码、分片重组与 CRC、魔数/版本/类型拒绝、主版本兼容策略与未握手白名单、HELLO/WELCOME 新字段往返、限流桶、FNV 向量、UTF 长度前缀；计算侧覆盖缓存键、TTL/LRU 统计、单飞与取消计数；区块侧覆盖预测坐标、三态迁移与陈旧清理；媒体侧覆盖状态机迁移与缺失资源反馈。

## 性能基准

任务书要求的性能基准（缓存路径、并发合并、序列化吞吐、分片重组、预测开销、高负载背压）本轮未取得可信基线：本机为低配机器且不在本地执行 Gradle，离线 runner 只跑正确性用例、没有稳定的计时环境与足够样本量，任何百分比提升都会是编造。因此本模块不做性能回归声称；待 CI 或真实部署环境具备基准条件时再补测，届时的口径与原始数据应随结果一并公开。

## 服务端编译验证（CI）

本模块全部服务端源（含 `NexusSession`、`NexusManager`、`NexusTransport`、`NexusComponent`、`NexusDiagnostics`、`NexusMetrics`、`NexusChunkIntelligence` 及其 Hooks、`MediaService`、`HubComputeRunner`、`NexusConfig`、`CustomPacketPayload`/`ServerGamePacketListenerImpl` 补丁）已在 GitHub Actions 的 `Mili CI` 中随 `./gradlew :lmili-server:createPaperclipJar` 用真实 paperweight 环境完整编译通过（commit `4abfd47c`，run 46263441799，Build Paperclip Jar 与 Post-Build Verification 均 success）。此前静态核对阶段发现并修复了以下真实缺陷（均由真实编译或测试暴露）：`NexusComponent.onStart` 曾跨包引用 package-private 的 `BuiltInComponents.CAP_TASKS`（会编译失败），已改为组件私有常量；`NexusChunkIntelligence` 的 clampedValues 计数器此前只声明不自增，已在 clamp 触发点补齐。此外还修复了离线测试暴露的三处实现 bug（区块状态帧缓冲区 21→25 字节、媒体 stop 无法删除轨道、计算取消双计数）与五处测试断言错误。

## 已知限制

`NexusConfig` 中 `inbound_frames_per_tick` 与 `outbound_queue_capacity` 目前仅有声明与范围校验，没有运行时消费方：入站限流由每会话字节桶承担，出站为同步直发、没有队列。二者保留为后续实现预留，不应被理解为已生效功能。客户端 Mod 的加载与初始化已在真实 26.2 客户端验证（早期「映射不可用」结论系误判，已废弃）；区块/计算结果的渲染与媒体播放尚未接线，也未与服务端联机，详见 `nexus-client/README.md`。

## CI 与部署验证

推送后 CI 会执行完整的 Gradle 编译与测试（含 `scanJarForBadCalls`）。游戏内行为（握手、预取效果、音频播放）需要在真实客户端与服务端联调，属于部署验证，本任务未进行，也不声称已验证。
