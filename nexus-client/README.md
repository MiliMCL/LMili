# LMili Nexus 客户端组件（Fabric 26.2）

配套 `lmili-server` 内 `fun.bm.mili.nexus` 服务端模块的唯一客户端 Mod。
频道固定为原版 `custom_payload`：`lmili:nexus`，协议主版本 2、次版本 2，
实现策略为 Exact Protocol Lock（主版本不等即拒绝，不降级、不猜测字段）。

## 当前状态

| 部分 | 状态 |
| --- | --- |
| 纯 Java 协议核心（`protocol/compute/media/chunk/client`） | **已验证**：Temurin JDK 25 离线编译通过；JUnit 6.0.3 共 3 containers / 13 tests 全部成功 |
| Gradle 工程（无 Loom，直接以本地 jar 编译） | **已验证**：`gradlew -p nexus-client build` 成功，产出 `build/libs/lmili-nexus-client-26.2-R0.1.jar` |
| Fabric Mod 交互层（类型注册、HELLO、WELCOME/ERROR 反馈） | **已验证**：真实 26.2 Fabric 客户端（XMCL 实例 `26.2-fabric0.20.1`）加载并初始化成功，日志出现 `[Nexus] client mod initialized (protocol 2.1, channel lmili:nexus)`，实例 `logs/nexus-client-boot.log` 留有启动标记 |
| 与服务端的完整联机握手 | **已验证**：本地 LMili paperclip 服务端（`nexus.enabled=true`）+ 本 Mod，HELLO→WELCOME 成功，服务端 `/nexusdiag` 可见 `sessions=1 handshaked=true`（客户端只留 debug 日志）；首轮曾暴露「HELLO 逻辑负载未封帧」缺陷（服务端报 bad magic），修复后复测线上无错误 |
| 周期位置上报与 ACK 回执（CHUNK_POSITION / CHUNK_ACK，协议 2.1） | **已验证**：进服后按移动/静止以 10/30 tick 自适应上报位置，并在本地完整区块加载完成后回执 `CHUNK_ACK`；本地 paperclip `/nexusdiag` 实测 positionReports>0、positionRejects=0，服务端 acks>0 且追踪器 acked 持续增长（新 jar 复测 tracked=4 acked=3，GENERATED→ACKED 平均时延 52ms、峰值 98ms），服务端据此完成惰性/积极预取与 REQUESTED→GENERATED→ACKED 闭环。是否启用及档位由服务端配置 `chunk_prediction_aggressive` 决定，客户端只负责如实上报 |
| 心跳保活（PING/PONG） | **已实现并验证**：每 100 tick 发送空负载 PING，服务端原样回 PONG；不携带数据、仅作活性探测（服务端侧 ping 计数已加入诊断，并随本地 paperclip jar 实机验证，实测 pings=68） |
| 计算/区块下行处理 | **已验证**：WELCOME 后自动提交只读演示（sha256-hex + 区块订阅），真实客户端收到 COMPUTE_RESULT（status=0，len=64，缓存命中 cached=false→true）与 CHUNK_STATE_UPDATE 并正确解析处理（据 hasPrediction 记录待回执坐标）。早期版本会把这些内容镜像到聊天栏，现已按「普通玩家无需也无法据此诊断」移除，只留 debug 日志 |
| 媒体指令与缺失反馈 | **协议闭环已验证**：演示轨道请求不存在的资源 nexus:missing_demo，服务端扇回 MEDIA_PLAY，客户端收到后直接回 MEDIA_FEEDBACK(MISSING_RESOURCE)，服务端日志出现 reported missing resource on track nexus-e2e-demo |
| 媒体真实播放 | **已实现（部分）**：MEDIA_PLAY 会对已在客户端注册的声音（`SoundManager.getSoundEvent(Identifier)` 非空）调用 `SimpleSoundInstance` 走原版 `SoundEngine` 真实发声，支持音量/循环/起始 tick；资源不存在时如实回执 MISSING_RESOURCE，不伪造播放。PAUSE/RESUME/VOLUME/LOOP/SEEK 因 `SoundEngine` 未公开单实例控制接口，只记 debug，不伪装生效 |
| 通知渲染 | **已实现（部分）**：SERVER_NOTIFY 的 TITLE/SUBTITLE/ACTIONBAR 渲染到原版 HUD（`Gui.hud`）；CHAT/TOAST 只记 debug |
| 资源包协同 | **已接线**：RESOURCE_PACK_PUSH 只记 debug 并回执 RESULT=DISCARDED（下载仍由原版资源包流程完成，本 Mod 不接管） |
| 通用透传 | **已接线**：入站 PASSTHROUGH 解析并记 debug；出站由插件 API 发起 |
| 客户端事件 | **已接线**：握手后自动发送演示事件 `nexus.demo.event`（带 REPLY_REQUESTED），服务端回 EVENT_RECEIPT |
| 玩家侧 Nexus 提示输出 | **诊断输出已移除**：Mod 不再把握手/计算/区块/媒体等诊断细节输出到聊天栏/HUD，也不再为每个事件记 INFO 日志；仅保留启动标记、握手被拒与 NOT_HANDSHAKED 重试等低频告警。插件通过 notify API 主动下发的标题/动作栏按设计渲染 |

## 26.2 映射问题的结论（已修正）

早期判断「26.2 无 Yarn/官方 mappings，因此客户端不可构建」是**错误**的，现已废弃。
取证结论：

- 官方 26.2 客户端 jar（`~/.minecraftx/versions/26.2/26.2.jar`，39,193,383 B）内部
  `net.minecraft.*` 类即为 Mojang 可读名（mojmap），本身可直接编译，无需任何重映射。
- `meta.fabricmc.net` 上 Yarn 最新仅到 1.21.11、intermediary 的 26.x 条目为 `0.0.0`
  占位，这些只影响「需要 intermediary 的开发环境」，对本工程无影响。
- 因此本工程不使用 Fabric Loom，而是用 JDK 25 + 本地 jar 直接编译打包。

## 构建

前置：JDK 25、仓库根 wrapper（Gradle 9.4.1）、本机 `.minecraftx` 下已下载的
26.2 客户端 jar / fabric-loader / fabric-api 与 libraries。

```bash
cd <repo>
./gradlew -p nexus-client build     # JAVA_HOME 指向 JDK 25
```

依赖路径解析顺序：Gradle 属性 `-Pnexus.mcJar/-Pnexus.loaderJar/-Pnexus.apiJar`
→ 环境变量 `NEXUS_MC_JAR/NEXUS_LOADER_JAR/NEXUS_API_JAR` → 本机常见位置。
fabric-api 主 jar 不含真实 API 类，构建脚本会把 `META-INF/jars/*.jar`
（networking-api-v1、fabric-api-base 等）解包进编译类路径；MC 运行库
（`org.slf4j`、`com.mojang.logging`、netty 等）取自 `.minecraftx/libraries`。

测试：`src/test` 覆盖协议帧往返、常量一致性、魔数/版本/类型拒绝、分片重组、
payload 编解码。运行需真实 MC/Fabric 类，故测试运行时同样使用上述本地 jar。

## 部署与运行

产物即普通 Fabric mod jar，放入实例 `mods/` 即可被 Loader 扫描：

```
nexus-client/build/libs/lmili-nexus-client-26.2-R0.1.jar
  -> ~/.minecraftx/instances/26.2-fabric0.20.1/mods/
```

加载成功的判据（任选其一）：

- 游戏进程输出出现 `[Nexus] client mod initialized (protocol 2.1, channel lmili:nexus)`；
- 实例 `logs/nexus-client-boot.log` 出现带时间戳的初始化记录；
- 联机后服务端 `/nexusdiag` 显示 `sessions=1 handshaked=true`（客户端不产生玩家可见提示，故不以此作判据）。

> 说明：若自行用命令行复刻 XMCL 的启动参数，注意原始命令中
> `-DFabricMcEmu= net.minecraft.client.main.Main` 是**单个含空格的 argv 元素**；
> 拆分传递会让 `Main` 变成主类，从而以原版方式启动并完全绕过 Fabric Loader。

## 与服务端的镜像关系

`src/main/java/fun/bm/mili/nexus/{protocol,compute,media,chunk}` 是从
`lmili-server/src/main/java/fun/bm/mili/nexus/` 镜像而来的纯 Java 子集
（唯一例外是 `protocol/NexusProtocol.java`：服务端版持有
`net.minecraft.resources.Identifier`，客户端镜像改为 `String` 常量）。
除该类型差异外不得改动；一致性由
`src/test/java/.../NexusClientProtocolTest.java` 锁定。

两端各自向 26.2 官方 `custom_payload` 类型表登记一次 `NexusPayload`：
服务端在核心补丁 `CustomPacketPayload.codec(fallback, types)` 中合入，
客户端在 `onInitializeClient` 中调用 `PayloadTypeRegistry` 的
`clientboundPlay()/serverboundPlay().register(...)`。未登记时官方
FallbackProvider 会静默丢弃负载字节。

## 已知限制

- 音频解码播放**部分接线**：只对客户端已注册的声音通过 `SimpleSoundInstance` 走原版声音引擎真实播放；暂停/恢复/音量变更/循环切换/跳转不做假装实现，仅记 debug。缺失资源通过
  MEDIA_FEEDBACK(MISSING_RESOURCE) 如实回报。
- 死亡引发 ERROR 8（send HELLO first）已修复：早期服务端 reap 把玩家死亡当成下线
  清理会话，复活后位置上报持续被拒（实测每 30 秒一条，即聊天栏限流后的频率）。
  服务端已改为仅按连接状态兜底；客户端新增自愈——收到 code 8 时自动重发 HELLO
  （3 秒限流），避免任何原因的服务端会话重建演变成持续报错。
- 三态中的 ACKED 已闭环：Mod 以 `ClientChunkCache.getChunk(x, z, ChunkStatus.FULL, false) instanceof LevelChunk`
  判定本地已加载后回执，未加载不伪造回执，同一坐标去重；未采用包接收事件 mixin，
  属于本地缓存轮询式确认（可能滞后于真正收到区块包数 tick）。
- 心跳 PING 为空负载周期帧，服务端只保证原样回 PONG，无活性超时踢出策略，
  也不作为下线判据；服务端另对连接正常但长时间零入站的会话做限流告警（已随本地
  paperclip jar 运行，本次联机未触发）。
- 错误不对玩家呈现：服务端 ERROR 只记客户端 debug 日志，不进聊天栏（玩家无法据此
  诊断）；NOT_HANDSHAKED 仍会先触发自动重发 HELLO 自愈，握手版本/能力不匹配时
  保留一条 warn 供排查。
- 本机可用内存约 1.6GB，低配机器上游戏可能因 native 内存不足崩溃，
  与 Mod 无关；使用启动器默认内存设置时建议关闭其它程序。
