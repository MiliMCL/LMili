# RegionTickPool：LMili 并行 Chunk Tick 说明

> **本文档区分三类数字：代码实际参数、理论推导、实测数据。理论推导不是结论，
> 实测数据只引用已有的真实测试并标注版本与方法。没有标注来源的加速比一律不存在。**

---

## 一、背景

Folia 将世界划分为多个 Region，每个 Region 独立调度 tick，但单个 Region
内部的 chunk 在原版路径下由一个 tick 线程串行处理。RegionTickPool 在
Region 内部把 chunk tick 切成 slice 并行执行，全部 slice join 后 tick
才进入下一阶段。

## 二、实现（代码现状，26.2）

- 派发范围：region 的 entity-ticking chunks（与原版
  `iterateTickingChunksFaster` 同集合）；快照失败回退 owned chunks。
- 切片：`sliceSize` 默认 16，另有自适应切片；并行路径把 slice 大小
  放宽到约每 worker 4 片（`total / (SLICE_WORKERS * 4)`），避免小
  slice 的提交开销淹没收益。chunk 数低于 `parallelismThreshold`
  （默认 4）时单 slice 执行。
- 执行：slice 提交到专用 `SLICE_POOL`（`MiliTickThread` worker，
  数量 = `worker-count` 配置，默认 `max(2, CPU-1)`，启动时读取、
  改动需重启）；多 region 按 region 分队列轮转派发，在飞上限 =
  worker 数。tick 线程自己跑 slice 0，其余 slice 在 worker 上并行，
  `awaitTickCompletion` join 后才返回。`use-virtual-threads` 只影响
  旧 WorkerPoolManager，不决定 chunk slice 是否并行（virtual/platform
  两种模式共用同一真并行执行体）。
- 所有权：worker 执行前安装 region 上下文（`currentTickingRegion` +
  regionized data + 委托 ownership），moonrise `TickThread` 所有权
  校验据此通过；executor 逐 chunk 按 32×32 section memo 验证所有权，
  非 owner chunk 跳过（由真正 owner 执行），不会整段放行。
- 随机刻唯一执行者：LMili dispatch 是随机刻的唯一执行路径，原版遍
  由覆盖账本门控（每 tick claim、完整执行后结清；timeout/partial/
  not-run 不结清，下一 tick 原版遍补跑）。随机刻速度取 gamerule
  `randomTickSpeed`（默认 3），与原版一致。
- 超时与栅栏：slice 超时后先有界等待 150ms（= 3 个名义 tick 周期
  的收尾宽限）；仍未结束则登记 straggler fence，栅栏未清期间该
  region 的 chunk/entity/spawn 阶段整段跳过，不与未结束 slice 并发
  写同一批 chunk/实体。连续零完成的 region 临时降级单 slice。
- 实体 tick：本分支不做实体并行（实体阶段仅受 straggler fence
  门控保护）；`chunk-parallel-mode=serial` 既有配置保留（单 slice
  执行），默认 parallel。

### 行为差异（必须知道）

- 同一 Region 内不同 chunk 的 tick 时序与串行路径不再严格一致：
  相邻 chunk 的随机刻/方块更新可能并发。单 chunk 内部逻辑不变；
  依赖跨 chunk 精确时序的场景（跨 chunk 红石同步等）需自行验证。
- 随机刻速度此前误传 tickrate（默认 20，约为原版 6.7 倍）且与原版
  遍双跑；现已修正为 gamerule 值且只跑一遍——作物生长、树叶腐烂、
  冰雪融化等速度会回到原版水平，这是行为修正，不是性能回退。

## 三、理论推导（不是实测，不是结论）

阿姆达尔定律 $S = 1 / ((1-P) + P/N)$ 只给出上限形状：可并行比例 P
与并行度 N 任一不足，加速比都会迅速饱和。本文不给 P 的估计值——
它随世界内容（实体密度、红石、插件）变化，没有普适数字。

切片算术示例（只说明切分，不说明耗时）：默认参数下 16 个 chunk
低于并行收益区（单 slice 或少量 slice），不是「16 chunk = 4
slice」；slice 数由 `ceil(total / actualSliceSize)` 决定，
`actualSliceSize` 见第二节。旧版文档的 4/16/32/64 chunk 加速表
与 `sliceSize=16` 自相矛盾，已删除。

## 四、实测数据（已有真实测试）

以下为 **26.3** 在 Enzonic 托管服上的单 region 方法压测（superflat、
每 bot 点 50 只僵尸、view/sim distance 8、每档 5 分钟 TPS 采样）：
它测的是单个 region 内部的并行度，不代表 Folia 家族多 region
扩展能力。

| 档位 | opt23 单次 TPS | 三轮中位 TPS |
|------|---------------|-------------|
| 20 bot | 19.95 | 19.95 |
| 50 bot | ~12.7 | 12.8 |
| 100 bot | ~5.4 | 5.74 |

注：100 bot 单次运行实体累积约 11.9k（名义 10k），该档数字带
此 caveat。**26.2 尚无同口径实测**，本文不编造 26.2 数字；
26.2 真并行落地后需按同方法补测再引用。

## 五、兼容性与限制

| 项目 | 状态 |
|------|------|
| Minecraft 版本 | 26.2 |
| JDK | 25+ |
| Folia API | 保留 |
| 跨 chunk 时序敏感行为 | 需自行验证（见第二节） |
| 生产环境 | 先在测试环境压测，再逐步放量；关注 `/miperf` 的 region 指标（timeouts/errors/uncovered claims/straggler fences） |

并行是固定调度路径，没有关闭开关；TPS 异常时先看 `/miperf` 指标与
日志中的 fence/partial 记录定位，而不是找开关。

## 六、配置

配置在 `lmili_config.toml` 的 `[experiment.region_tick_pool]` 段
（不是独立文件）。常用项（默认值以代码为准）：

```toml
[experiment.region_tick_pool]
worker-count = 0            # 0 = max(2, CPU-1)，启动时读取
parallelism-threshold = 4
slice-size = 16
use-virtual-threads = true  # 只影响旧 worker 池，见第二节
```

`max-workers-per-region` 不限制 SLICE_POOL 的单 region 在飞 slice
数（多 region 公平性由轮转派发保证），仅约束旧 platform worker
分配路径。

## 七、常见问题

### 加速比是多少？

没有普适数字。理论上限见第三节，实测见第四节（仅 26.3、单
region 方法）。旧版文档的「4-14 倍」是无依据推导，已删除。

### 会改红石/生电机制吗？

单 chunk 逻辑不变；跨 chunk 时序可能并发，极端时序场景需验证。
随机刻速度已回到 gamerule 原版值（见第二节行为差异）。

### 插件兼容吗？

Folia API 不变。假设「同 region chunk 严格串行 tick」的插件内部
逻辑可能受跨 chunk 并发影响，需在测试环境验证。

## 八、技术参考

| 文件 | 说明 |
|------|------|
| `ChunkTickDispatcher.java` | slice 派发、SLICE_POOL、straggler fence、随机刻账本 |
| `executor/LMiliTickExecutor.java` | slice 执行体、所有权验证、gamerule 随机刻速度 |
| `RegionTickDispatcher.java` | region tick 入口、entity 阶段栅栏、指标汇总 |
| `RegionTickPoolConfig.java` | 配置参数与默认值 |
