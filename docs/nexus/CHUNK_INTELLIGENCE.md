# Nexus 区块需求预测

## 目标与边界

在不绕过原版区块生命周期的前提下，提前一步请求玩家即将进入的区块，减少首次进入时的生成卡顿。模块只调用 Moonrise 已提供的异步加载入口 `ChunkSystemServerLevel.moonrise$loadChunksAsync(BlockPos, int, Priority, Consumer<List<ChunkAccess>>)`（与 `PlayerChunkPreloader`、`CrossRegionChunkPreloader` 相同用法），自行维护"需求 → 权威就绪 → 客户端已接收"三个状态，不新增任何加载路径、不直接写世界。

## 三态语义

`ChunkStateTracker` 为每个被追踪区块维护互斥状态：

| 状态 | 含义 |
| --- | --- |
| `REQUESTED` | 预取请求已提交，等待结果 |
| `GENERATED` | Moonrise 回调确认该区块已在服务端权威侧就绪 |
| `ACKED` | 客户端回执已收到，表示玩家实际收到 |

`markRequested` 对已存在键返回 false（去重）；`markGenerated`/`markAcked` 只在未 ACKED 时迁移，避免旧回调覆盖新状态。快照输出 requested/generated/acked 三态计数与 pending = tracked − acked、hitRate = min(1, acked/tracked)。追踪器有容量上限（默认每玩家 512，下限 64）与陈旧清理（默认 600 秒，仅清理非 ACKED 项）。

## 预测算法

`ChunkPredictor` 是纯数学组件。速度估计要求至少两个等长采样且时间差为正；预测时先剔除低于 0.01 方块/tick 的速度，再把方向归一化，落点为 `pos + dir * lookahead * 16`，区块坐标用 `floorDiv` 以正确处理负坐标。`lookahead` 夹在 `[0,8]`，为 0 或无有效速度时返回 null（计入 predictionSkips）。

## 运行时机与保守性

预测在区域 tick 线程执行（`EntityTickDispatcher` 的 Layer 4c 经 `NexusChunkIntelligenceHooks` 触发），只在 `regionTickIntervalTicks`（默认 20）分频后运行，并对同一预测键去重。请求半径取订阅值与配置的交集并 clamp 到 `[0,8]`，越界时回落到配置默认值并累加 clamped 计数。中心点取预测区块中心 `(chunkX<<4)+8`，优先级固定为 `Priority.NORMAL`——不抢占更高优先级的加载，也不阻塞区域 tick。加载回调只标记状态并计数，不接触世界状态。

状态推送按 `chunk_state_push_interval_ticks`（默认 20）节流，内容为 `requested/generated/acked/pending` 与预测坐标；发送失败仅 debug 记录（受出站字节桶限制），不影响预测本身。

## 入站消息

`CHUNK_SUBSCRIBE`（`byte enable | int radiusChunks | int lookaheadChunks`）：启用时写入订阅并 clamp 参数，停用时移除订阅与去重记录；随后立即推送一次状态。`CHUNK_ACK`（两个 int）标记对应区块为 ACKED 并计数。`CHUNK_PREDICT_QUERY` 只触发一次状态推送。未知消息返回 INVALID_REQUEST；服务关闭或缺少 bit1 能力时返回 FORBIDDEN。

## 生命周期与指标

玩家退出移除全部六张表；`reap` 清理零追踪的会话；`shutdown` 清空。指标含 subscriptions、tracked、generated、acked、prefetches、generatedCallbacks、acks、skips、clamped。相关配置：`chunk_prediction_enabled`（默认 true）、`chunk_prediction_radius_chunks`（2）、`chunk_prediction_lookahead_chunks`（2）、`chunk_prediction_interval_ticks`（20）、`chunk_prediction_max_tracked_per_player`（512）、`chunk_state_push_interval_ticks`（20）。
