# Nexus 构建与测试

## 范围与硬性限制

任务原约束为不启动客户端/服务器做联机验证、且不在本地执行 Gradle；后经任务方明确要求「必须看见 Fabric 26.2 mod 可加载」并进一步解除本地构建限制，现已在本地完成真实 26.2 Fabric 客户端加载验证与本地 paperclip 服务端的端到端联机（HELLO→WELCOME 握手、共享计算请求/结果闭环、区块订阅/状态帧、媒体缺失资源反馈、客户端自适应位置上报 CHUNK_POSITION 驱动的惰性/积极双档预取、CHUNK_ACK 三态闭环），并在本地以限堆单 worker 跑通 `:lmili-server:test` 与 `:lmili-server:createPaperclipJar`，把新构建的 paperclip jar 部署进验证服务端，复测了诊断增强（PING 计数、GENERATED→ACKED 时延、静默会话告警）与死亡回归。仍未执行的：多玩家/多区域场景下的预取效果验证与任何性能基准。

## 构建环境

| 项 | 值 |
| --- | --- |
| JDK | 25（release 25；本地离线验证使用 Temurin 25.0.5.1+2） |
| Gradle | 仓库自带 wrapper 9.4.1 |
| 核心构建 | paperweight / hyacinthusweight，MC 26.2 |

lmili-server 的测试依赖为 JUnit Jupiter/Platform/Suite 6.0.3、Mockito 5.22.0、Hamcrest 2.2，`tasks.test` 使用 `useJUnitPlatform`；测试任务沿用仓库约定：包含 `**/*Test.class` 与 `**/*TestSuite.class`、`forkEvery = 1`、`excludeTags("Slow")`，且 `check` 依赖 `scanJarForBadCalls`。Nexus 新增测试均为 `*Test`，会被自动纳入。

## 本轮实际执行的验证

早期先用 Temurin JDK 25 的 `javac` 离线编译 `nexus` 下全部纯 Java 主源与测试源、再以 JUnit Platform Launcher 运行，确认可脱离 MC 运行时的部分无缺陷；本轮按任务方许可解除限制后改为直接在本地执行仓库 Gradle（Temurin 25，`--no-daemon --max-workers=1 -Dorg.gradle.jvmargs=-Xmx1400m`，适配低配机器），下表同时保留两类证据。

| 目标 | 结果 |
| --- | --- |
| 服务端 Nexus 全部单测（`./gradlew :lmili-server:test --tests "fun.bm.mili.nexus.*"`，JDK 25） | **成功**：14 个测试类 / 125 tests，0 skipped / 0 failed / 0 errors；含新增 `NexusExtensionMessagesTest` 9 例（事件/通知/资源包/透传编解码往返与边界拒绝） |
| 客户端工程纯 Java 协议核心 + payload/协议测试 | 编译通过；3 containers、13 tests found/started/successful、0 failed |
| 客户端 Gradle 构建（`gradlew -p nexus-client build`，JDK 25） | **成功**；产出 `lmili-nexus-client-26.2-R0.1.jar`（含 `fabric.mod.json` 与全部主源类） |
| 真实 26.2 Fabric 客户端加载（XMCL 实例 `26.2-fabric0.20.1`） | **成功**：Loader 列出的 119 个 mod 含 `lmili-nexus 26.2-R0.1`；游戏进入运行状态并输出 `[Nexus] client mod initialized (protocol 2.1, channel lmili:nexus)`，实例 `logs/nexus-client-boot.log` 写入启动标记 |
| 端到端联机握手（本地 paperclip 服务端 + 本 Mod） | **成功**：服务端 `nexus.enabled=true` 后组件 ready；进服发送 HELLO→收到 WELCOME，能力掩码 0xf，服务端版本 `lmili-nexus/26.2-R0.1`；首轮暴露客户端未封帧缺陷（bad magic），修复后复测无错误 |
| E2E：共享计算闭环 | **成功**：客户端提交白名单任务 `nexus.compute.sha256-hex`，收到 `COMPUTE_RESULT` status=0、len=64；重复提交命中缓存（cached=false→true），服务端 `/nexusdiag` 可读 compute 计数 |
| E2E：区块订阅与状态推送 | **成功**：客户端发送 `CHUNK_SUBSCRIBE(enable,radius=2,lookahead=1)`，收到 `CHUNK_STATE_UPDATE` 并解析处理（据 hasPrediction 记录待回执坐标，再由 tick 回 CHUNK_ACK） |
| E2E：客户端位置上报驱动预测锚点 | **成功**：客户端按移动/静止以 10/30 tick 自适应发送 `CHUNK_POSITION`；`/nexusdiag` 显示 positionReports>0、positionRejects=0，预测坐标随玩家移动变化（hasPrediction=true），上报→锚点→预测链路打通 |
| E2E：CHUNK_ACK 三态闭环 | **成功**：客户端在本地完整区块加载完成后回执 `CHUNK_ACK`；新 jar 联机实测 `/nexusdiag` 中 `acks=7`、chunk 追踪器 `acked` 从 0 持续增长（与服务端计数一致），REQUESTED→GENERATED→ACKED 全链路贯通；同坐标去重生效，未加载不伪造回执 |
| E2E：新服务端进程下死亡回归复测 | **成功**：重建控制台管线后 `/kill xucy10`，reap 连续多轮仍 `sessions=1 handshaked=true caps=CapabilitySet[...]`，无任何 NOT_HANDSHAKED / ERROR 8，死亡期间 positionReports 继续增长且 rejects=0（连接状态兜底判据有效） |
| 本地服务端单测（`./gradlew :lmili-server:test --tests "fun.bm.mili.nexus.*"`，Temurin 25 限堆单 worker） | **成功**：BUILD SUCCESSFUL in 1m 7s；14 个测试类 / 125 tests，0 skipped / 0 failed / 0 errors |
| 本地 `createPaperclipJar`（Temurin 25 限堆单 worker） | **成功**：BUILD SUCCESSFUL in 1m 52s；产出 `lmili-paperclip-26.2-R0.1.jar` 115,433,878 字节（21:43:26），内嵌 patched 条目 `META-INF/versions/26.2/lmili-26.2.jar`，两步解压核验含 `pings`（NexusMetrics）与 `ackDelayAvg`（NexusChunkIntelligence）标记 |
| 服务端诊断增强（PING 计数 / ACK 时延 / 静默会话告警） | **已验证**：`NexusMetrics` 增 `pings` 计数并进 summary；`ChunkStateTracker` 记录 GENERATED 时间戳，`/nexusdiag` 输出 ackDelayAvg/ackDelayMax；reap 对连接正常但 >120s 零入站的会话做 60s 限流 warn（不踢人、不作下线依据）。该代码已随本地 paperclip jar 构建并部署实测：`/nexusdiag` 显示 pings=68、ackDelayAvg=52ms、ackDelayMax=98ms；静默告警随 jar 运行，本次联机会话始终有入站故未触发 |
| E2E：新 jar 部署后复测预测—预取—回执全链路 | **成功**：用真实水平速度（召唤僵尸攻击造成击退）驱动预测，`/nexusdiag` 中 `mode=aggressive subscriptions=1 tracked=4 generated=1 acked=3 generatedCallbacks=13 acks=3 ackDelayAvg=52 ackDelayMax=98`；客户端当时会把同一状态帧镜像到聊天栏（现该呈现已移除），其计数与服务端一致 |
| E2E：惰性预取闭环（修复位序后） | **成功**：`mode=lazy`，prefetches=14、generated=14、generatedCallbacks=46、skips=26；此前因 `ChunkPos.pack` 与 `ChunkKey.pack` 位序相反，generated 恒为 0（实测中复现），修复后 REQUESTED→GENERATED 迁移正常 |
| E2E：积极模式 | **成功**：`chunk_prediction_aggressive=true` 时 `mode=aggressive`，warmups=9、prefetches=26、generatedCallbacks=135；扫描节奏 ×4、半径/外推 +1、静止邻域预热均生效 |
| E2E：故障隔离与日志降噪 | **成功**：单玩家预测异常仅计入 isolatedFailures（debug）；入站与预测异常 warn 按 60 秒窗口限流，实测过程未出现刷屏告警 |
| E2E：媒体作用域扇出与缺失反馈 | **成功**：客户端请求不存在资源 `nexus:missing_demo`（SELF 作用域），服务端扇回 `MEDIA_PLAY`，客户端收到后直接回 `MEDIA_FEEDBACK(MISSING_RESOURCE)`，服务端日志出现 `reported missing resource on track nexus-e2e-demo`；真实发声路径已实现（对已注册声音走原版 `SoundEngine`），但本演示轨道指向不存在的资源，不产生声音也不伪造 |
| 死亡触发 NOT_HANDSHAKED（历史缺陷） | **根因确认并修复**：`NexusManager.reap` 曾把 `!player.isAlive()` 当下线判据，玩家死亡到 respawn 之间每 5 秒被清理会话，复活后客户端位置上报全部吃 `ERROR 8 send HELLO first`（旧日志实测 20:44–20:49 每 30 秒一条）。现仅按连接状态兜底，真正下线由 PlayerQuitEvent 负责 |
| E2E：死亡-复活后会话保持 | **成功**：`/kill xucy10` 后 11 秒（reap 已跑 2 轮）`/nexusdiag` 仍显示 `sessions=1 handshaked=true caps=CapabilitySet[compute, chunk_intelligence, media, fragmentation]`；复活后客户端持续收到 CHUNK_STATE_UPDATE 且无 ERROR 8，区块订阅未丢。新 jar 环境再复测：22:14:58 被僵尸击杀、22:15:20 `/kill` 连续两次死亡，事后 `/nexusdiag` 仍为 `sessions=1 handshaked=true`、protoErrors=0，两端日志均无 NOT_HANDSHAKED / ERROR 8 |
| 客户端玩家侧 Nexus 提示移除 | **已完成并验证**：按「普通玩家无需也无法据此诊断」移除 Mod 向聊天栏/HUD 输出的全部文本与逐事件 INFO 日志（同时删除聊天限流字段与 `shouldShowError`/`info` 辅助方法），仅保留启动标记、握手被拒与 NOT_HANDSHAKED 重试等低频告警，其余运行细节降为 debug。重新 `./gradlew -p nexus-client build`（BUILD SUCCESSFUL in 14s，`lmili-nexus-client-26.2-R0.1.jar` 86,041 字节）并把新 jar（SHA1 `BC121963…`）部署进实例 `mods/` 后复测：功能链路不变（`/nexusdiag`：sessions=1 handshaked=true、pings=10、subscriptions=1、tracked=8 generated=2 acked=6、acks=6、ackDelayAvg=23ms / ackDelayMax=29ms、protoErrors=0），客户端日志只剩 `[Nexus] client mod initialized` 启动标记、无任何逐事件输出 |

早期离线验证用的临时目录（含 stub 与 runner）已删除；本地构建与实机联调另使用工作区内 `.tmp-nexus-verify/`（被 `.gitignore` 的 `.tmp-*` 规则忽略）存放验证服务端、客户端启动脚本与控制台桥脚本、运行日志，未混入版本库。协议测试覆盖帧编解码、分片重组与 CRC、魔数/版本/类型拒绝、主版本兼容策略与未握手白名单、HELLO/WELCOME 新字段往返、限流桶、FNV 向量、UTF 长度前缀；计算侧覆盖缓存键、TTL/LRU 统计、单飞与取消计数；区块侧覆盖预测坐标、三态迁移与陈旧清理；媒体侧覆盖状态机迁移与缺失资源反馈。

## 性能基准

任务书要求的性能基准（缓存路径、并发合并、序列化吞吐、分片重组、预测开销、高负载背压）本轮未取得可信基线：本机为低配机器，本地虽已能完成 Gradle 构建与单测，但只跑了正确性用例，没有稳定的计时环境与足够样本量，任何百分比提升都会是编造。因此本模块不做性能回归声称；待 CI 或真实部署环境具备基准条件时再补测，届时的口径与原始数据应随结果一并公开。

## 服务端编译验证（CI）

本模块全部服务端源（含 `NexusSession`、`NexusManager`、`NexusTransport`、`NexusComponent`、`NexusDiagnostics`、`NexusMetrics`、`NexusChunkIntelligence` 及其 Hooks、`MediaService`、`HubComputeRunner`、`NexusConfig`、`CustomPacketPayload`/`ServerGamePacketListenerImpl` 补丁）已在 GitHub Actions 的 `Mili CI` 中随 `./gradlew :lmili-server:createPaperclipJar` 用真实 paperweight 环境完整编译通过（commit `4abfd47c`，run 46263441799，Build Paperclip Jar 与 Post-Build Verification 均 success）。此前静态核对阶段发现并修复了以下真实缺陷（均由真实编译或测试暴露）：`NexusComponent.onStart` 曾跨包引用 package-private 的 `BuiltInComponents.CAP_TASKS`（会编译失败），已改为组件私有常量；`NexusChunkIntelligence` 的 clampedValues 计数器此前只声明不自增，已在 clamp 触发点补齐。此外还修复了离线测试暴露的三处实现 bug（区块状态帧缓冲区 21→25 字节、媒体 stop 无法删除轨道、计算取消双计数）与五处测试断言错误。

## 已知限制

`NexusConfig` 中 `inbound_frames_per_tick` 与 `outbound_queue_capacity` 目前仅有声明与范围校验，没有运行时消费方：入站限流由每会话字节桶承担，出站为同步直发、没有队列。二者保留为后续实现预留，不应被理解为已生效功能。客户端 Mod 已在真实 26.2 客户端完成加载、初始化与端到端联机（握手 + 只读演示 + 自适应位置上报驱动的双档预取 + CHUNK_ACK 三态闭环）；媒体真实发声已部分接线（PLAY/STOP），暂停/恢复/音量/循环/跳转与多人预取效果未验证。客户端另有每 100 tick 的空负载 PING 心跳，服务端原样回 PONG 并已计入诊断（新 jar 实测 pings=68），但仍无超时踢出策略。死亡引发的 NOT_HANDSHAKED 已修复并经 E2E 验证（见上表），客户端另在收到 code 8 时自动重发 HELLO 自愈。服务端诊断增强（pings 计数、ackDelayAvg/ackDelayMax、静默会话限流告警）已随本地 paperclip jar 构建并实机验证：pings=68、ackDelayAvg=52ms、ackDelayMax=98ms；静默告警逻辑随 jar 运行，但本次单机会话始终有入站，未产生告警样本。性能基准无可信数据，不做任何百分比声称。

## CI 与部署验证

推送后 CI 会执行完整的 Gradle 编译与测试（含 `scanJarForBadCalls`）。游戏内行为已在本轮做真实验证（真实客户端 × 本地 paperclip：握手、计算闭环、区块状态帧、媒体缺失反馈、自适应位置上报驱动的惰性/积极预取、CHUNK_ACK 三态闭环、PING 计数与 ACK 时延、两次死亡回归）；服务端单测与 paperclip 构建也已在本地 Gradle 环境跑通。多玩家/多区域预取效果、真实发声与性能表现属于部署验证，本任务未进行，也不声称已验证。
