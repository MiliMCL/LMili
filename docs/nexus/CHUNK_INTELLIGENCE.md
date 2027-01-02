# Nexus 区块需求预测

## 目标与边界

在不绕过原版区块生命周期的前提下，提前一步请求玩家即将进入的区块，减少首次进入时的生成卡顿。模块只调用 Moonrise 已提供的异步加载入口 `ChunkSystemServerLevel.moonrise$loadChunksAsync(BlockPos, int, Priority, Consumer<List<ChunkAccess>>)`（与 `PlayerChunkPreloader`、`CrossRegionChunkPreloader` 相同用法），自行维护"需求 → 权威就绪 → 客户端已接收"三个状态，不新增任何加载路径、不直接写世界。预测锚点优先采用客户端 Mod 周期上报的位置（协议 2.1 的 `CHUNK_POSITION`），服务端对上报做新鲜度与偏差校验后使用，失败时回退本地权威位置；上报本身不产生任何加载动作。

## 三态语义

`ChunkStateTracker` 为每个被追踪区块维护互斥状态：

| 状态 | 含义 |
| --- | --- |
| `REQUESTED` | 预取请求已提交，等待结果 |
| `GENERATED` | Moonrise 回调确认该区块已在服务端权威侧就绪 |
| `ACKED` | 客户端回执已收到，表示玩家实际收到 |

`markRequested` 对已存在键返回 false（去重）；`markGenerated`/`markAcked` 只在未 ACKED 时迁移，避免旧回调覆盖新状态。快照输出 requested/generated/acked 三态计数与 pending = tracked − acked、hitRate = min(1, acked/tracked)。追踪器有容量上限（默认每玩家 512，下限 64）与陈旧清理（默认 600 秒，仅清理非 ACKED 项）。三态中的 ACKED 由客户端 Mod 在本地完整区块加载完成后回 `CHUNK_ACK` 形成闭环，实测 `/nexusdiag` 中 acked 与 acks 均持续增长（证据见 [BUILD_AND_TEST.md](BUILD_AND_TEST.md)）。

## 位置上报与预测锚点

客户端 Mod 通过 `CHUNK_POSITION` 上报自身位置（float x/y/z，共 12 字节）：检测到水平位移时每 10 tick（约 0.5 秒）一帧，静止时放宽到每 30 tick（约 1.5 秒），两种频率都满足服务端的样本新鲜度上限。服务端收到后先做解码与范围校验（有限数、|x|/|z| 不超过 30,000,000），拒绝只计数并回 ERROR，不向网络线程抛异常。通过校验的样本带时间戳保存；预测时仅当样本年龄不超过 2000 ms 且与服务端本地权威位置的水平偏差不超过 80 格时才作为锚点，否则回退本地 `blockPosition()`。速度分量一律取服务端权威的 `player.getDeltaMovement()`，不信任客户端上报的速度。

## 双档模式：惰性 / 积极

配置 `chunk_prediction_aggressive` 选择档位。惰性（默认）保持原语义：在 `chunk_prediction_interval_ticks` 分频后、速度达标且预测键变化时提交预取。积极档把扫描节奏提高四倍（`cadence = interval/4`，下限 1 tick），外推距离与请求半径各加 1（均夹到 `[0,8]`），并在速度不足无预测时按 100 tick 节流预热锚点所在 chunk 的邻域，保证站立或慢速时脚下区块也已就绪。两档都只做保守预取，不改变原版区块生命周期。

## ChunkPos 与 ChunkKey 的位序换算

Mojang `ChunkPos.pack(x,z)` 把 x 放在低 32 位、z 放在高 32 位，而本模块 `ChunkMessages.ChunkKey.pack(x,z)` 相反（x 高 z 低）。异步加载回调最初直接使用 `chunk.getPos().pack()` 标记 GENERATED，导致三态永远停在 REQUESTED、generated 恒为 0；现已改为 `ChunkKey.pack(pos.x(), pos.z())`，并在 `ChunkMessagesTest` 中补了回归断言（校验两种打包方式不等价、ChunkKey 布局稳定可解包）。排查此类问题时应记住两套 key 不可混用。

## 预测算法

`ChunkPredictor` 是纯数学组件。锚点来自上节的 `resolveAnchor`（上报位置或本地权威位置），输入速度取服务端 `getDeltaMovement()`。速度估计要求至少两个等长采样且时间差为正；预测时先剔除低于 0.01 方块/tick 的速度，再把方向归一化，落点为 `pos + dir * lookahead * 16`，区块坐标用 `floorDiv` 以正确处理负坐标。`lookahead` 基础值夹在 `[0,8]`，积极档再 +1 并夹到 `[0,8]`；为 0 或无有效速度时返回 null（计入 predictionSkips），此时惰性档跳过、积极档转邻域预热。

## 运行时机与保守性

预测在区域 tick 线程执行（`EntityTickDispatcher` 的 Layer 4c 经 `NexusChunkIntelligenceHooks` 触发），按上节档位分频运行，并对同一预测键去重。每个玩家的预测流程独立 `try/catch`：单人异常计入 `isolatedFailures` 并只记 debug，不中断同 region 其他订阅者，也不把异常抛回 tick 线程；整轮扫描外层另有兜底，异常日志限流为 60 秒一条 warn、其余 debug，避免刷屏。请求半径取订阅值与配置的交集并 clamp 到 `[0,8]`，越界时回落到配置默认值并累加 clamped 计数。中心点取预测区块中心 `(chunkX<<4)+8`，优先级固定为 `Priority.NORMAL`——不抢占更高优先级的加载，也不阻塞区域 tick。加载回调只标记状态并计数，不接触世界状态。入站帧解析异常由 `NexusTransport` 以 60 秒窗口限流记录，位置上报拒绝只计数、不回抛。

状态推送按 `chunk_state_push_interval_ticks`（默认 20）节流，内容为 `requested/generated/acked/pending` 与预测坐标；发送失败仅 debug 记录（受出站字节桶限制），不影响预测本身。

## 入站消息

`CHUNK_POSITION`（3 个 float，12 字节）为客户端周期位置上报，校验通过后写入样本供预测锚点使用，格式或范围异常只计数并回 ERROR。`CHUNK_SUBSCRIBE`（`byte enable | int radiusChunks | int lookaheadChunks`）：启用时写入订阅并 clamp 参数，停用时移除订阅与去重记录；随后立即推送一次状态。`CHUNK_ACK`（两个 int）标记对应区块为 ACKED 并计数；客户端 Mod 收到状态推送后，用本地缓存查询确认对应完整区块已加载（`getChunkSource().getChunk(x, z, ChunkStatus.FULL, false) instanceof LevelChunk`）才回执该坐标，同一坐标去重，未加载时不伪造回执。`CHUNK_PREDICT_QUERY` 只触发一次状态推送。未知消息返回 INVALID_REQUEST；服务关闭或缺少 bit1 能力时返回 FORBIDDEN。

## 生命周期与指标

玩家退出移除全部状态表（订阅、追踪器、去重键、tick 计数、推送/预热 tick、预测标记与位置样本共 8 张并发表）；`reap` 清理零追踪的会话；`shutdown` 清空。指标输出为 `mode/subscriptions/tracked/generated/acked/prefetches/warmups/positionReports/positionRejects/generatedCallbacks/acks/ackDelayAvg/ackDelayMax/skips/clamped/isolatedFailures`，其中 ackDelayAvg/ackDelayMax 为 GENERATED→ACKED 毫秒时延的均值与峰值（仅诊断观测，不参与任何决策）；新构建 jar 的本地联机复测已取到非零样本（ackDelayAvg=52ms、ackDelayMax=98ms），确认该闭环可观测。相关配置：`chunk_prediction_enabled`（默认 true）、`chunk_prediction_aggressive`（默认 false）、`chunk_prediction_radius_chunks`（2）、`chunk_prediction_lookahead_chunks`（2）、`chunk_prediction_interval_ticks`（20）、`chunk_prediction_max_tracked_per_player`（512）、`chunk_state_push_interval_ticks`（20）。
