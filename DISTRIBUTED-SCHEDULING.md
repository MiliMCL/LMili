# LMili 分布式协调调度（Distributed Coordination Scheduling）

> 新分支设计与实现说明。按三层架构组织：
>
> - **A. 多调度器自治协调**：每个调度器独立管理一部分
>   Region，通过协调机制交换负载信息、分配任务。
> - **B. 分布式任务队列**：多个工作线程共享任务池，
>   由协调机制动态领取任务。
> - **C. 分层调度**：上层负责全局负载协调，下层调度器
>   独立执行局部任务。
>
> 状态：三层核心路径已落地并接进 region tick；同机 A/B
> 证明分布式优于统一（50/100 bot：17.8/8.6 对 17.3/7.6
> TPS，各单轮）后，统一调度顶层骨架 + 分布式底层
> （hybrid，§12）已落地并设为默认
> （`experiment.distributed_scheduling.mode`，可回退
> `distributed` / `unified`）。hybrid 未经 CI 编译与
> 运行时验证，见 §9/§12。

## 1. 旧统一调度长什么样（改造前）

region tick 入口是 `ServerLevel.mili$tickRegion`（patch 0001），
0003 把 chunk / entity / block-entity 三个 phase 包成 Runnable，
交给 `RegionTickDispatcher.executePhaseDag`。中央协调点有三处：

| 中央协调点 | 位置 | 做什么 |
|---|---|---|
| 中央 phase DAG | `ModernDagTickExecutor` / `DagExecutionEngine` | 全局系统图编译、phase 节点排序与派发 |
| 共享 scheduler 转发 | `RegionTickDispatcher.drainDeferredOps` → `MiliScheduler` | 跨 region deferred chunk op 提交为 `RegionTask` 路由到目标 owner |
| 全局 slice 公平队列 | `ChunkTickDispatcher.FairSliceExecutor`（SLICE_POOL） | slice worker 载体池 + per-region 队列轮转派发 + 配额 |

问题不在性能数字本身，而在结构：phase 顺序、跨 region
投递、公平份额都收敛到全局组件，region 之间没有对等的
协调协议；全局队列/锁的争抢随 region 数放大，且新功能
只能继续往中央调度器里加。三层架构把「全局协调」收窄
为只做负载分配（C），把执行决策下放给自治调度器（A）
与 region 单元，把任务分发变成共享池动态领取（B）。

## 2. 设计目标与红线

目标：

- C 层只协调负载：收集负载、分配/再平衡 region，
  不执行 tick、不决定 phase 顺序、不领取任务。
- A 层自治：每个调度器独立管理一部分 region，本地
  决策任务分配与窃取，彼此交换负载信息。
- B 层共享领取：工作线程从共享任务池动态领取，
  带所有权/epoch 校验、背压、优先级、公平性下限。
- region 单元自治：本地 phase 顺序、邮箱两阶段
  prepare/commit、epoch/租约、背压重试归 region 自己。

红线（不变）：

- **不自建线程**：tick 载体仍是既有 region tick 线程，
  slice 并行仍走既有 slice worker 池。三层代码零线程创建；
  C 层再平衡由 tick 路径机会式触发。
- **lmili.json / 插件 API 不变**：`Mili.scheduler()` 适配层
  原样保留（见 §7 迁移点）。
- **世界状态安全不牺牲**：region 绑定任务与跨 region
  消息只在目标 region 的 tick 线程、tick 边界执行；
  prepare 不触碰世界状态；abort 只发生在执行前或以
  异常暴露，不假装可回滚。
- **不抄 Folia/Canvas 实现**：协议为 LMili 自有设计
  （负载交换 + 分配 epoch/租约 + 邮箱两阶段），
  phase 本体与 slice 分区逻辑未动。
- 并行恒开：分布式模式不引入 serial 回退；phase 本体
  内部的 chunk/entity/spawn/block 并行与旧模式相同。

## 3. 三层架构

```
┌─ C 上层：全局负载协调 ──────────────────────────────────┐
│ GlobalLoadCoordinator                                    │
│ 周期收集负载 → 广播 peer view → 分配/再平衡/迁移决策    │
│ （epoch/租约保护；不执行 tick、不领任务、不排 phase）    │
└──────────────▲──────────────────────────┬────────────────┘
        负载快照│                          │分配/迁移
┌──────────────┴──────────────────────────▼────────────────┐
│ A 中层：多调度器自治协调                                  │
│ AutonomousScheduler × N，各管一部分 Region                │
│ 本地决策：任务分配、窃取开关、负载发布、peer view 决策   │
└──────────────┬──────────────────────────┬────────────────┘
        提交任务│                          │领取/窃取
┌──────────────▼──────────────────────────▼────────────────┐
│ B 下层：分布式任务队列                                    │
│ DistributedTaskQueue（有界共享池）                        │
│ tick/slice 载体动态领取：优先级/aging/公平/背压/epoch    │
└──────────────┬───────────────────────────────────────────┘
               │ region 绑定任务由该 region 载体领取
┌──────────────▼───────────────────────────────────────────┐
│ region 单元：RegionLocalScheduler                         │
│ 本地 phase 顺序、邮箱两阶段、epoch/租约、背压重试        │
│ 跨 region 消息经 RegionDirectory 路由到目标邮箱           │
└──────────────────────────────────────────────────────────┘
```

组件（`fun.bm.mili.lmili.thread.distributed`）：

| 层 | 类 | 职责 |
|---|---|---|
| C | `GlobalLoadCoordinator` | 负载收集/广播、region 分配、再平衡、迁移、分配租约 |
| A | `AutonomousScheduler` | 管一部分 region、发布负载、任务分配、窃取决策、无绑定任务领取 |
| B | `DistributedTaskQueue` | 有界共享任务池、动态领取、优先级/aging/公平、背压、epoch 重入队 |
| — | `LoadSnapshot` | 负载交换格式（SchedulerLoad / RegionLoad 值对象） |
| — | `RegionLocalScheduler` | region 单元：phase 本地顺序、邮箱、重试、去重、tick 计量 |
| — | `RegionMessage` | 跨 region 信封，两阶段状态机、幂等键 |
| — | `RegionDirectory` | 三层装配 + regionId 路由表 + prepare 投递 |
| — | `DistributedSchedulingConfig` | `experiment.distributed_scheduling.*` 配置 |

接入点（`RegionTickDispatcher`，仅两处分流 + tick 后记账）：

1. `executePhaseDag`：distributed 时走 region 单元
   `executeTickPhases(...)`（本地 phase 顺序，B 层领取
   本地任务），不经中央 DAG；tick 后 `afterRegionTick`
   续分配租约、按预算领取无绑定任务、机会式 C 层再平衡。
2. `drainDeferredOps`：distributed 时跨 region op 构造
   `RegionMessage` prepare 到目标邮箱（背压留发送方重试），
   不经共享 `MiliScheduler` 转发；同 region 直接执行不变。

生命周期：region 销毁钩子摘除 C 层分配并关闭其单元
（未结清消息 abort 计数）；dispatcher 关停时 `closeAll`
关闭全部单元与 B 层队列。统计经 `getStats()` 并入
`/miperf` 出口（三层计数 + region 单元聚合）。

### slice 载体池的定位

`FairSliceExecutor`（SLICE_POOL）保留。它是**执行载体**，
不是协调者：不决定 phase 顺序、不协调跨 region 语义，
只把各 region 已决定要跑的 slice 分发给既有 worker。
B 层队列承载的是 region 本地任务与无绑定任务；
slice 分区任务的本地队列化 + 窃取列入 §8 迁移步骤，
不在本轮强行替换已验证的 slice 路径。

## 4. 层间协议

### 4.1 C↔A 负载交换格式

A 层周期性发布 `LoadSnapshot.SchedulerLoad`（不可变值对象）：

| 字段 | 含义 |
|---|---|
| `schedulerId` / `regionCount` | 调度器 id、所管 region 数 |
| `totalTickEmaNanos` | 所管 region 的 tick 耗时 EMA 之和 |
| `queueDepth` | B 层队列中归属本调度器的深度 |
| `mailboxBacklog` / `retryBacklog` | 邮箱/重试总积压 |
| `publishedNanos` | 发布时刻（新鲜度判定） |
| `regions[]` | 每 region 明细：tick EMA、邮箱、重试、排队任务 |

负载分口径三层共用：`tickEma + queueDepth×10µs +
(mailbox+retry)×1µs`（等效纳秒）。C 层 `exchangeLoads()`
收集全部快照并广播 peer view 给每个 A 层调度器
（调度器之间不直接互连，交换经协调机制完成）；
A 层据 peer view 做窃取决策，C 层据同一批快照做
分配/再平衡，避免两层对「谁忙」判断不一致。

### 4.2 C 层分配、再平衡与迁移

- **分配**：新 region 分配给负载分最低的自治调度器
  （无快照时以 region 数为代理），分配记录带
  `epoch=1` 与租约过期时间；重复分配幂等。
- **再平衡触发**：tick 路径机会式调用 `maybeRebalance()`
  （默认间隔 5s，CAS 保证同时只有一个 tick 线程执行，
  其余跳过，不阻塞 tick）。判定：最忙负载分超过均值
  `(1+阈值)` 且与最闲差超过均值阈值比例（默认 25%）。
- **迁移选择**：最忙调度器上负载分最小、冷却期外
  （默认 30s）、租约未过期、且迁走后目标不超过最忙
  当前负载的 region；每轮限量（默认 4）。
- **迁移协议（不丢消息）**：epoch 递增 → 归属从源
  调度器切到目标调度器 → region 单元更新 B 层
  home/epoch。邮箱、重试队列、本地 epoch、去重集都在
  region 单元对象内，整体转移不丢失；B 层队列中旧
  epoch 任务领取时校验失败并以新 epoch 重入队
  （不丢、不重复执行）。
- **租约**：分配租约由 region tick 续租（默认 30s）；
  过期 region 不参与迁移（可能已销毁/停滞，先观察），
  不中断 tick —— 世界状态安全优先于协调新鲜度。

### 4.3 A 层任务分配与窃取

- **任务分配**：region 绑定任务进 B 层并标记
  home = 所属自治调度器 + regionId + 分配 epoch，
  只能由该 region 的 tick 载体领取；无绑定任务标记
  home 后任意 worker 可领，home 决定公平轮转与
  窃取归属。提交到不归自己管的 region 直接拒绝计数。
- **窃取决策（本地决策，不问 C 层）**：自己队列深度
  低于窃取阈值（默认 8）且 peer view 显示某对端深度
  达到阈值时开启窃取。窃取只针对无绑定任务 ——
  region 绑定任务的所有权随 region 分配走，不被窃取。
- **窃取纪律（B 层执行）**：worker 先领自己 home 的
  任务；自己无任务时可窃取对端；自己有任务时只在
  对端积压达到阈值且被窃任务为 HIGH 时才跨 home 领取，
  避免负载均衡退化为无序抢占。

### 4.4 B 层任务领取语义

- **动态领取**：`claimNext(worker, home, region, allowUnbound,
  allowSteal, stealMinDepth)` 返回领取凭证 `Claim`；
  领取方先做 epoch/所有权校验，通过后 `execute()`
  （恰好一次，凭证不可复用），不通过则 `requeue`
  以新 epoch 重入队（超限 abort 计数）。
- **选择序**：有效优先级（HIGH/NORMAL/LOW，等待超
  50ms aging 提升一级，防低优先级饿死）→ home 已
  服务计数（公平轮转，防单调度器洪泛挤占全池，
  公平性下限）→ 入队序 FIFO。
- **背压**：池有界（默认 65536），满时 offer 返回
  `BACKPRESSURE`，提交方显式拒绝并计数，不无界堆积、
  不静默丢弃；关闭后 offer 返回 `REJECTED`，队列中
  未结清任务全部 abort 计数。
- **失败隔离**：任务 body 抛异常转 FAILED 并向上抛，
  领取方计数后继续下一条，不阻断 worker/tick。
- **实现注记**：单锁任务表 + 领取时线性扫描选优。
  典型深度是「每 region 本地任务 + 无绑定任务」，
  远小于 slice 分区量级，领取发生在 tick 边界而非
  slice 热路径；深度长期破万时换分桶堆并保持同一
  选择语义（§8）。

### 4.5 region 单元与跨 region 两阶段协议

1. **prepare**（发送方 tick 内，任意线程可调）：构造信封
   （本地 seq + 发送方 epoch），经目录投递到目标邮箱。
   目标侧只做关闭检查 → 去重检查 → 记录目标 epoch →
   有界入队，不执行 payload、不触碰世界状态。结果四态：
   `ACCEPTED` / `DUPLICATE` / `BACKPRESSURE`（发送方
   本地保留重试）/ `REJECTED`（显式计数）。
2. **commit**（目标 region tick 边界、租约内、phase 本体
   之前）：FIFO 取出（每 tick drain 预算），超龄判定
   通过后 CAS `PREPARED→COMMITTED` 并在目标 tick 线程
   执行 payload；单条异常 abort 该条并计数，不阻断 tick。
3. **epoch 超龄**：每 region epoch = 本地 tick 数；
   `当前 epoch - prepare epoch > max-message-age-epochs`
   （默认 200）则 abort 不执行，过期操作不落地。
4. **租约**：tick 入口认领，只有持有者能 drain 邮箱/
   领取本地任务并递增 epoch；认领失败（同 region 并发
   tick，不应发生）fail-safe：照常跑 phase 本体、跳过
   drain、计数 + warn。租约不跨 tick、不跨 region 持有，
   无跨 region 锁序与死锁面。
5. **背压重试**：邮箱有界（默认 4096/region），满则
   发送方留本地重试 outbox（有界），每 tick 重投；
   超上限 abort + 计数 + warn。每条消息结局都落在
   committed / duplicate / aborted / rejected 计数之一，
   静止态可对账。
6. **本地任务**：`submitLocal` 进 B 层共享池（绑定
   region + 分配 epoch），tick 边界由本 region 载体
   领取执行（邮箱 commit 之后、phase 之前，预算内）。

## 5. 与旧统一调度的差异

| 维度 | unified（旧） | distributed 三层（新，默认） |
|---|---|---|
| 全局协调 | 中央 DAG 排序 + 共享 scheduler 转发 | C 层只做负载分配/再平衡，不执行 tick |
| region 归属 | 无（全局组件统一管） | A 层多调度器各管一部分，负载交换 |
| phase 顺序 | 中央 DAG 系统图排序派发 | region 本地顺序（与旧串行屏障等价） |
| 本地任务 | 无统一入口 | B 层共享池，tick 载体动态领取 |
| 无绑定任务 | 共享 scheduler 队列 | B 层领取 + A 层窃取决策 |
| 跨 region 投递 | 共享 MiliScheduler RegionTask 转发 | 目标邮箱两阶段 prepare/commit |
| 背压 | 共享队列无界/拒绝语义分散 | 邮箱/任务池有界 + 显式背压/拒绝计数 |
| 顺序保证 | 经共享队列，无 FIFO 保证 | 目标邮箱 FIFO；任务池优先级/公平序 |
| 超龄/幂等 | 无 | epoch 超龄 abort；(source,seq) 去重 |
| slice 执行 | SLICE_POOL 公平队列 | 不变（执行载体，非协调者） |
| 插件 API | Mili.scheduler() | 不变（适配层保留，见 §7） |

phase 本体、slice 分区、spawn/entity/block 并行逻辑
两模式完全相同；切换模式只换协调层，可直接 A/B 对照
TPS/MSPT 与计数。

## 6. 配置

`lmili_config.toml` → `[experiment.distributed_scheduling]`：

| 键 | 默认 | 说明 |
|---|---|---|
| `mode` | `hybrid` | `hybrid`（统一顶层骨架+分布式底层，§12）/ `distributed`（纯三层）/ `unified`（旧）；非法值回退 unified。改后建议重启 |
| `frame-max-skew-frames` | 4 | §12 commit 水位偏斜帧数（1 帧=50ms） |
| `frame-plan-interval-ms` | 1000 | §12 全局预算计划重算间隔 |
| `frame-active-window-ms` | 5000 | §12 region 活跃窗口（frontier 输入） |
| `commit-gate-force-age-epochs` | 20 | §12 commit 门逃生阀 epoch 数 |
| `report-merge-window-ms` | 200 | §14.1 非关键上行报告合并窗口（0 = 不合并） |
| `backpressure-surge-threshold` | 1 | §14.1 背压增量达此值视为关键报告立即上递 |
| `policy-cooldown-ms` | 3000 | §14.3 策略反向调整冷却（0 = 无冷却） |
| `policy-hysteresis-percent` | 7 | §14.3 全局预算进入/退出阈值滞回带宽（百分点） |
| `exception-isolation-threshold` | 3 | §14.5 窗口内异常达此数隔离 region |
| `exception-window-ms` | 10000 | §14.5 异常计数窗口 |
| `exception-isolation-ms` | 30000 | §14.5 异常隔离时长（到期自动解除） |
| `scheduler-count` | 0（自动） | A 层自治调度器数；0 = 核心数/2 钳制 2..8。改后建议重启 |
| `task-queue-capacity` | 65536 | B 层共享任务池容量。改后建议重启 |
| `rebalance-interval-ms` | 5000 | C 层再平衡间隔（tick 路径机会式触发） |
| `imbalance-threshold-percent` | 25 | 再平衡触发阈值（负载分不均比例） |
| `max-migrations-per-round` | 4 | 每轮最多迁移 region 数 |
| `migration-cooldown-ms` | 30000 | 同一 region 两次迁移最小间隔 |
| `assignment-lease-ms` | 30000 | 分配租约时长（tick 续租） |
| `steal-min-depth` | 8 | A 层窃取阈值（对端队列积压） |
| `unbound-claim-budget-per-tick` | 1 | 每 tick 领取无绑定任务上限（0 = 不领取） |
| `mailbox-capacity` | 4096 | 每 region 邮箱容量 |
| `retry-capacity` | 4096 | 每 region 发送方重试队列容量 |
| `drain-budget-per-tick` | 1024 | 每 tick commit/本地任务/重投上限 |
| `max-message-age-epochs` | 200 | 消息最大存活 epoch |
| `max-retry-attempts` | 200 | 背压重试上限 |
| `overload-protection-enabled` | true | §10.1 过载自适应预算 |
| `tick-budget-ms` | 40 | 过载判定：tick EMA 阈值 |
| `overload-drain-percent` | 25 | 过载时 drain 预算保留比例 |
| `deadline-scheduling-enabled` | true | §10.2 B 层 EDF |
| `deadline-urgency-ms` | 10 | 截止时间紧迫窗口 |
| `health-check-enabled` | true | §10.3 健康熔断 |
| `degraded-threshold-percent` | 50 | 熔断触发：负载超均值比例 |
| `degraded-rounds` | 3 | 熔断所需连续超载轮数 |
| `transfer-protocol-enabled` | true | §10.4 跨 region 转移协议 |
| `transfer-timeout-ms` | 5000 | 转移 accept/ack 超时窗口 |

默认 hybrid 的理由：A/B 已证明分布式底层优于统一，
顶层骨架是其上的既定下一步；默认旧模式等于新代码
不跑、问题不暴露。兼容面：已有配置显式写了
`mode = "distributed"/"unified"` 的不受默认变更影响；
未写 mode 的升级到 hybrid。回退一键可切
（`mode = "distributed"` 纯三层 / `"unified"` 旧路径），
phase 本体不变使回退风险只限于协调层本身。

运行中改 mode：下一 tick 起按新模式协调；已在邮箱/重试
队列的消息仍按分布式协议在目标 tick 边界结清
（切回 unified 后邮箱不再 drain，未结清消息滞留到切回
distributed 或 region 销毁时 abort 计数。**正式切换
请重启**，避免此滞留窗口；配置注释已声明。）

## 7. 插件 API 兼容与迁移点

- `Mili.scheduler()` / `UnifiedSchedulerAPI` / lmili.json
  声明方式：**不变**。插件任务仍经既有适配层与共享
  scheduler 路由，两模式行为一致。
- 内部迁移点：`RegionTickDispatcher.getRegionDirectory()`
  暴露三层装配；内部代码可经 `getOrCreate(regionId)`
  提交本地任务/跨 region 消息，经
  `autonomousSchedulerOf(regionId)` 提交无绑定任务，
  经 `coordinator()` 查看分配/再平衡状态。未来插件 API
  若要暴露分布式调度，应在此之上加适配，不直接暴露
  信封/任务类型。
- DAG 系统注册（`registerDagSystem`）：unified 模式下
  仍生效；distributed 模式下 phase 不经 DAG，注册的
  自定义系统不会被 phase 路径驱动（slice 执行系统仍由
  ChunkTickDispatcher 内部路径使用）。依赖自定义 DAG
  系统的内部功能应留在 unified 模式，或迁移为本地任务/
  跨 region 消息。启动日志打印 `schedulingMode`，
  stats 暴露模式，不是静默失效。

## 8. 迁移步骤（后续）

1. **本分支（已落地）**：三层协调（C 分配/再平衡、
   A 自治/窃取、B 共享领取）+ region 单元两阶段；
   旧模式可切换；计数进 /miperf。
2. 插件 RegionTask 路由改走邮箱/B 层（适配层内部切换，
   API 不变），共享 scheduler 只剩 global/async 任务。
3. slice 分区任务进 B 层本地队列化 + worker 窃取，
   FairSliceExecutor 退化为纯载体池或移除轮转；
   B 层深度破万时换分桶堆（保持选择语义）。
4. UnifiedRuntime 成本预测改为 A 层负载快照上报
   （只读聚合），去掉全局运行时装配。
5. 验证充分后删除 unified 路径与 DAG phase 接线
   （保留 DAG 代码供 slice 系统或整体移除，另行决策）。

每步独立可回退，不要求一次到位。

## 9. 验证状态与风险

已做：

- 纯逻辑单测：`RegionLocalSchedulerTest`（phase 顺序、
  commit 时机、去重、背压、超龄、关闭结清）、
  `DistributedTaskQueueTest`（B 层领取隔离、优先级、
  公平轮转、窃取纪律、背压、epoch 重入队、失败隔离）、
  `ThreeLayerSchedulingTest`（C 分配分散、负载交换广播、
  本地任务经 B 层、窃取决策、迁移不丢消息、再平衡
  迁移、销毁重建、unified 可切换）、
  `DistributedSchedulingConfigTest`（模式解析）。
  CI 不跑测试时这些用例是契约文档，手动跑
  `:lmili-server:test` 可验证。
- 静态自查：括号平衡、引用完整、文件尾换行、
  分布式包零线程创建；未改任何 patch 文件
  （接入点全在 Java 侧），无 hunk 账目问题。

未验证（按顺序）：

1. **CI 编译**是第一道（本地未编译，用户确认后推送）。
2. 运行时：distributed 默认模式下 region tick 是否正常
   推进、跨 region deferred op 是否按预期 commit、
   再平衡迁移是否抖动、/miperf 三层计数是否对账、
   与 unified 的 TPS/MSPT A/B。
3. 长时间/多 region 下负载分口径是否合理（tick EMA
   与积压折算权重）、迁移频率、窃取是否真减等待、
   B 层扫描深度与领取开销。
4. region 销毁/重建、关停时未结清消息/任务的 abort
   计数；模式运行中切换的滞留窗口（§6）。

主要风险：

- 再平衡抖动：负载分噪声导致 region 来回迁移。
  已有阈值、每轮限量、冷却、目标不超载四重防抖，
  仍需运行时观察迁移计数与 TPS 曲线。
- commit 时机变化：跨 region op 从「共享 scheduler
  择机执行」变为「目标下一 tick 边界、phase 前执行」。
  时序更确定，但依赖旧时序的隐含假设需运行时观察。
- 邮箱/任务池洪泛：异常路径大量投递时背压重试与
  领取占用 tick 预算；预算与容量可调，计数可观测。
- 去重集有界淘汰：极端情况下超旧信封重试可能越过
  去重窗口重复执行；重试上限 200 次 << 去重容量
  8192，正常路径不可达。

## 10. 补充功能（4 个）

### 10.1 负载感知 tick 预算 / 过载降级（region 单元 + A 层）

- **解决什么**：region tick 已超预算时，邮箱 commit/
  本地任务/无绑定领取还在往 tick 里塞活，MSPT 尾部
  被协调开销拉长。
- **机制**：tick 耗时 EMA 超 `tick-budget-ms`（默认
  40ms）判定过载；过载 tick 内 drain 预算按
  `overload-drain-percent`（默认 25%，下限 16）缩减，
  LOW 本地任务延期（不丢弃，负载回落自动执行），
  tick 后无绑定任务领取暂停。phase 本体与 HIGH/NORMAL
  落地不受影响 —— 降级的是协调附加活，不是模拟质量。
- **配置**：`overload-protection-enabled` /
  `tick-budget-ms` / `overload-drain-percent`。
- **计数**：`overload_ticks`、`low_deferred`、
  `overload_unbound_skipped`（region stats + 目录聚合）。
- **风险**：EMA 滞后使降级进出慢半拍；LOW 任务在
  持续过载下长期延期（可观测，计数暴露）。

### 10.2 截止时间调度 EDF（B 层）

- **解决什么**：时效性任务（过期结果无价值/有害）
  在优先级/公平序下可能排队到过期还被执行。
- **机制**：`offer/submit*` 可带 nanoTime 截止时刻；
  距截止小于 `deadline-urgency-ms`（默认 10ms）的
  任务按最早截止优先（EDF）抢占正常序；过期未领
  任务在领取扫描时 abort 计数、永不执行。只对显式
  带截止时间的任务生效，无截止任务语义不变。
  入口：`DistributedTaskQueue.offer(..., deadline, ...)`、
  `AutonomousScheduler.submit{Region,Unbound}Task(p, deadline, ...)`、
  `RegionLocalScheduler.submitLocal(p, deadline, ...)`。
- **配置**：`deadline-scheduling-enabled` /
  `deadline-urgency-ms`（关闭时截止时间被忽略）。
- **计数**：`task_deadline_offered/expired/met/missed`。
- **风险**：调用方误标截止时间会丢任务 —— 语义即
  「过期不执行」，文档与 API 注释已声明。

### 10.3 调度器健康度 / 过载熔断（C 层判定 + A 层执行）

- **解决什么**：某自治调度器持续过载时，再平衡
  阈值判定可能因均值被拉高而不触发，新 region 还
  继续往它身上分配。
- **机制**：负载交换时判定，负载分超均值
  `degraded-threshold-percent`（默认 50%）连续
  `degraded-rounds`（默认 3）轮 → 降级：C 层停
  分配新 region、再平衡优先迁出（绕过不均阈值）、
  降级者不窃取、对端窃取其无绑定任务的阈值减半。
  回落到均值 (1+阈值/2) 内恢复（迟滞防抖）。
- **配置**：`health-check-enabled` /
  `degraded-threshold-percent` / `degraded-rounds`。
- **计数**：`scheduler_degraded_transitions`、
  `scheduler_recovered_transitions`、`degraded_schedulers`，
  每调度器 stats 带 `degraded`。
- **风险**：负载分口径噪声导致误熔断；连续轮数 +
  迟滞双重防抖，仍需运行时观察。

### 10.4 跨 region 转移协议（region 邮箱两阶段）

- **解决什么**：实体/所有权跨 region 转移需要
  「目标先接、源后放」的恰好一次协议，裸消息
  投递无法表达超时与复制防护。
- **机制**：`RegionDirectory.beginTransfer(source,
  target, label, targetAccept, sourceRelease, onAbort)`：
  accept 消息经目标邮箱在目标 tick 执行 → ack 回源
  邮箱 → 源 tick 执行 release。状态机
  PREPARED→ACCEPTED→COMMITTED；accept 前超时
  ABORTED（onAbort 在源 tick 执行，迟到 accept
  跳过，不复制）；accept 后 ack 超时 UNKNOWN
  （不回滚、不 release，所有权留在目标；迟到 ack
  仍可 COMMITTED）。超时清扫由源 tick 后记账
  机会式触发，无自建线程。
- **配置**：`transfer-protocol-enabled`（关闭时
  `beginTransfer` 返回 -1 不投递）/
  `transfer-timeout-ms`（默认 5000）。
- **计数**：`transfer_begun/accepted/committed/
  aborted/unknown/late_accept_skipped/in_flight`。
- **风险**：UNKNOWN 转移需调用方凭 stateOf/计数
  人工对账；协议只保证不复制、不丢所有权，
  不保证源副本及时释放。

测试：`DistributedFeaturesTest` 覆盖四功能契约
（过载延期/恢复、EDF 抢占/过期 abort、熔断停
分配、转移 accept→release/超时 abort/UNKNOWN
迟到 ack）。未验证：CI 编译、运行时过载判定与
熔断触发频率、转移协议接入真实实体迁移路径
（当前为协议层，生产调用方待迁移步骤接入）。

## 11. 空载快路径优化（031efdf6 spark 后）

压测证据（50 bot gx51moJsVy / 100 bot N9pIpMszNm）：
分布式协调自耗时仅约 0.7s/316s（tick 线程），邮箱/B 层/
转移在压测中恒空；与统一调度的差距主要来自 spawn/biome
忙时与 slice 等待的机器波动，而非协调开销本身。但每
region 每 tick 仍付空转成本：B 层全局 lock 空扫描、
renewLease 的 CHM 写 + Assignment 分配、租约监视器、
sweepTimeouts 的 CHM 迭代器、ABQ.size() 锁。本轮全部
改为空载快路径，语义不变：

- B 层 volatile 深度镜像：空池 claim/depth/窃取判定
  无锁返回（与领取先于并发 offer 的线性化等价）。
- renewLease 节流：剩余租期过半跳过，过期语义不变。
- 租约 CAS 化、epoch 单写者 volatile 化。
- 邮箱/重试/本地队列深度镜像：全空时 tick 只跑 phase。
- 转移清扫空表跳过；afterRegionTick 空池跳过无绑定领取。

预期：消除每 tick 协调空转与锁竞争抖动；TPS 收益
预计小（协调自耗时本就 <0.3%），分布式是否优于统一
调度需同机交错 A/B 复测判定，单轮数据受机器波动主导
（统一调度自身 50 档在 13.5–16.8 TPS 间波动）。

## 12. 统一调度顶层骨架 + 分布式底层（hybrid，默认）

前提已满足：同机同 jar A/B（aa4329b3，50/100 bot）
分布式 17.8/8.6 TPS 对统一 17.3/7.6，两档均高
（各单轮，机器波动仍在；正式结论需交错多轮）。
按既定路线实现：统一调度作顶层骨架，分布式三层
作底层，上下层高度耦合、闭环交互。`mode = "hybrid"`
为默认，`distributed`（纯三层）/`unified`（旧 DAG）
保留可切，phase 本体、slice、lmili.json、插件 API
三模式完全相同。

```
┌─ 顶层：统一调度骨架 UnifiedFrameSkeleton ────────────────┐
│ 全局帧时钟（50ms/帧）· canonical phase 序                 │
│ frontier/watermark 一致性边界 · 全局预算计划（周期重算）  │
└──────────────▲──────────────────────────┬────────────────┘
     上行上报   │ phase 推进/负载/积压/背压 │ 下行帧许可
┌──────────────┴──────────────────────────▼────────────────┐
│ 底层：分布式三层（C 全局负载协调 / A 自治调度器 /         │
│ B 分布式任务队列 / region 单元邮箱两阶段）—— §3 不变     │
└──────────────────────────────────────────────────────────┘
```

### 12.1 下行：帧许可 FramePermit

每 region 每 tick，`RegionDirectory.executeHybridTick`
向骨架 `beginFrame(regionId)` 领一帧许可（骨架用存的
上一 tick 报告发许可，begin 不上递，见 §13）：

- **全局帧号**：逻辑时钟（50ms/帧，与 20 TPS 名义周期
  对齐），跨 region 可比；region 不互相等待。
- **canonical phase 序**：commit → chunk → entity →
  block-entity，与旧统一 DAG 串行边同序；底层逐段
  `reportPhase` 上报，骨架只校验顺序（乱序计数不
  阻断，无 phase EMA 计量）。
- **本帧最终预算与指令**：drain（全局规模、积压加成、
  骨架判过载上限一次算完）、tick 后无绑定领取预算、
  LOW 任务准入、过载判定、窃取许可/阈值、home
  调度器降级状态。底层直接执行，不再本地复判。
- **commit 水位**：见 §12.3。

### 12.2 上行：负载上报与预算计划闭环

每 tick 只在结束 `endFrame(许可, RegionReport)` 上递
一次必要原始量：邮箱/重试/本地积压、tick EMA 原始值、
背压累计（骨架做差分）、home 调度器 id。过载/降级/
窃取/再平衡不在底层预判。骨架按计划间隔（默认 1s，
tick 路径机会式 CAS 单执行者）重算 `BudgetPlan`：
frontier、watermark、drain 规模、无绑定预算、LOW
准入，以及按 home 分组的各调度器降级/窃取指令与
再平衡源/目标（§13）。全局过载比例 ≥50% 时 drain
规模 50%、无绑定 0、LOW 不准入；≥25% 或窗口内有
背压增量时规模 75%（背压时无绑定暂停）。新计划经
下一帧许可下发、目录应用到组件 —— 底层上递原始量，
上层统一决策并调整组件，闭环。phase 本体永不受
骨架节流。

### 12.3 一致性边界：有界偏斜，不是锁步屏障

- **frontier** = 活跃窗口（默认 5s）内上报过的 region
  已完成帧的最小值；停滞/已卸载 region 自动排除，
  不拖住全局。
- **watermark** = frontier + `frame-max-skew-frames`
  （默认 4 帧 ≈ 200ms）。跨 region 消息 prepare 时
  打源帧戳（只打第一次，背压重试不重打），目标
  commit 时要求源帧号 ≤ watermark：快 region 的
  跨区操作最多领先慢 region 4 帧落地。队首被扣住
  时整队暂停保 FIFO。
- **逃生阀**：消息在目标邮箱等待超
  `commit-gate-force-age-epochs`（默认 20 tick）强制
  放行并计数；预算计划超活跃窗未重算时水位失效
  开放。骨架停滞永不无限期扣留消息。
- 未打戳消息（纯 distributed 模式产生）commit 门
  直接放行，模式切换不对账出问题。

与旧统一调度的关系：统一性恢复在「帧节奏、phase 序、
全局预算、一致性边界」四处，执行权仍在分布式底层
（region 自治、任务动态领取、负载再平衡），不回到
中央 DAG 派发与共享 scheduler 转发。自定义 DAG 系统
（`registerDagSystem`）在 hybrid 下与 distributed
相同不被 phase 路径驱动（启动日志/stats 暴露模式）。

### 12.4 配置与计数

配置见 §6 表（`frame-*`、`commit-gate-force-age-epochs`）。
计数进 /miperf：`frame_current/frontier/watermark/skew`、
`frame_plan_generation/drain_scale_percent/unbound_budget/
low_admitted/overloaded_ratio/active_regions/total_backlog`、
`frame_issued/completed/phase_reports/phase_violations/
stale_plan_permits/budget_adjustments/plans_computed`、
`frame_degraded_schedulers/steal_allowed_schedulers/
rebalance_source/rebalance_target`、
`distributed_commit_gate_held/forced`。
（`frame_phase_<phase>_ema_nanos` 已删：reportPhase
热路径不再做 EMA CAS，只保留 reports/violations。）

### 12.5 测试与风险

单测：`UnifiedFrameSkeletonTest`（假时钟：许可最终
预算、积压加成/骨架判过载、每 tick 一次上递语义、
phase 乱序计数、frontier 最小值、停滞排除、全局
过载/背压反馈、计划过期失效开放、重算间隔门、
窃取/降级/再平衡指令）、`HybridSchedulingTest`
（hybrid tick phase 序与帧上报、commit 门扣住→
水位推进放行、逃生阀、许可 drain 上限、LOW 准入
收紧、窃取指令领取、降级写回、migrateBest）、
`DistributedSchedulingConfigTest`（hybrid 解析）。

风险：

- commit 门引入跨区操作延迟（有界：偏斜帧数与逃生阀
  双上限）。压测中邮箱恒空，预计 TPS 影响可忽略；
  真实跨区负载下需观察 `commit_gate_held/forced` 与
  frontier skew，偏斜默认值可能要调。
- 全局预算收紧与过载上限在骨架内取 min 不叠乘，
  不会过度收紧；积压加成上限 4 倍基准，单 region
  协调活不挤占 phase。
- 热路径：每 tick begin 一次 CHM 查找读上一报告、
  end 上递一次快照，reportPhase 4 次本地序校验。
  §13 已削减重复判定与快照（见该节），仍需 spark
  复测确认无回归。
- frontier 由 tick 完成帧推进：某 region 长时间慢
  tick（非停滞）会持续压低 watermark，跨区消息
  批量等逃生阀。活跃窗只排除「不上报」，不排除
  「报得慢」——这是有界偏斜的语义本身，计数可见。

## 13. hybrid 分工强化：非必要上递统一，必要自治保留

原则：**把非必要的判断上递统一，必要的分布式
自调度再上递报告，由统一依照上递数据调整其他
组件。** 此前 hybrid 是「骨架判一遍、底层再判
一遍」：region 单元每 tick 本地判过载、drain 与
骨架预算取 min、LOW 再判断；上行快照每 tick 构造
两次（begin/end）且含多个 LongAdder 求和；
`reportPhase` 每 tick 4 次 EMA CAS；A 层每次领取
扫 peer view 判窃取；C 层周期 exchangeLoads 广播
peer view + 健康判定与骨架计划两套周期机制并行；
目录 tick 后再判过载暂停领取并调 C 层再平衡。
本节重构后 hybrid 只有一个决策点，纯
`distributed` 路径行为不变（本地/C 层判定原样）。

### 13.1 分工表

| 事项 | 上递统一（骨架决策） | 留自治（底层执行） |
|---|---|---|
| 帧节奏 / phase 序 | 全局帧号、canonical 序定义、序违规计数 | region 本地按序推进 phase 本体 |
| 过载判定 | 按上递 tick EMA 原始值与 `tick-budget-ms` 判定 | 只上递 EMA 原始值，不预判 |
| drain / LOW / unbound 预算 | 最终预算一次算完下发（全局规模、积压加成、过载上限） | 直接用许可预算 drain/领取，不取 min、不复判 |
| 健康 / 降级 | 按 home 分组负载、迟滞判定（阈值/轮数同配置） | 目录写回 A 层标记；C 层分配避开降级者 |
| 窃取许可 | 许可下发 `stealAllowed/stealMinDepth`（降级者不窃、对端降级阈值减半、无积压不对端开启） | A 层按指令领取；B 层领取纪律（自己有任务只窃 HIGH 等）不变 |
| 再平衡 | 计划给出源（最忙）/目标（最闲）调度器 | C 层 `migrateBest` 选候选并迁移（冷却/租约/epoch 保护不变） |
| commit 水位 | frontier/watermark、逃生阀参数 | 邮箱 FIFO commit、超龄 abort、两阶段协议 |
| region 分配 / 租约 | —（只经降级标记影响分配） | C 层 leastLoaded 分配、租约续期/过期判定 |
| 任务提交 / 领取执行 | —（只给预算与窃取指令） | B 层共享池、EDF、epoch 校验、背压拒绝 |
| 邮箱 / 重试 / 去重 | —（只看积压与背压累计） | region 单元本地状态，迁移整体转移不丢 |
| 转移协议 | — | 目标 accept → 源 release、超时清扫 |

上递报告精简为必要原始量：邮箱/重试/本地积压、
tick EMA 原始值、背压累计、home 调度器 id。去掉
`overloaded/committed/gate` 等预判与不参与决策的
字段（commit/gate 计数仍在单元本地 stats）。
每 tick 只在 `endFrame` 上递一次；`beginFrame`
用骨架存的上一报告发许可——许可反映上一 tick 的
状态，首帧用空报告（基准预算、不窃取），home
指令在首次上递后的下一帧生效。

### 13.2 统一如何调整其他组件

骨架计划（默认 1s，tick 路径机会式 CAS 单执行者）
按 `homeSchedulerId` 分组上递数据算各调度器负载
（tick EMA 和 + 邮箱/重试积压 ×1000 + 本地队列
积压 ×10000，与纯 distributed 负载分同口径），
产出 `SchedulerDirective`（降级、窃取许可/阈值）
与再平衡源/目标。目录在 `endFrame` 触发计划重算
时应用指令（同一计划代号只应用一次）：

- **A 层**：降级状态写回 `AutonomousScheduler`
  （计划未覆盖的调度器清掉陈旧标记），C 层
  leastLoaded 分配据此避开降级者；窃取指令经帧
  许可带给 tick 载体，`claimAndRunUnbound` 按指令
  领取，不扫 peer。
- **C 层**：再平衡指令经 `migrateBest(源, 目标)`
  执行一个候选迁移，不做 exchangeLoads 广播、
  不做健康判定。hybrid 不再调 `maybeRebalance()`，
  也不再本地判过载暂停无绑定领取（许可预算已含）。
- **region 单元**：许可的最终 drain/LOW/unbound
  预算与过载判定直接生效；phase 本体永不受节流。

阈值装配同源配置：`tick-budget-ms`、
`overload-protection-enabled`、
`overload-drain-percent`、`imbalance-threshold`、
`degraded-threshold/rounds`、`steal-min-depth`、
`health-check-enabled` 由目录注入骨架 `Params`，
与纯 distributed 的本地/C 层判定用同一组数值，
两条路径对「过载/降级/谁忙」的口径一致。

### 13.3 热路径削减

- 上行快照每 tick 2 次 → 1 次（只 endFrame）；
  快照内 LongAdder 求和 4 个 → 1 个（只背压累计）。
- region 单元每 tick 本地过载判定、drain 取 min、
  LOW 二次判断全部去掉（许可最终值直用）。
- `reportPhase` 去掉 EMA CAS 与时钟读，只留 permit
  本地序校验 + 违规计数；stats 删除
  `frame_phase_<phase>_ema_nanos`，保留
  `frame_phase_reports/violations`，新增
  `frame_degraded_schedulers/steal_allowed_schedulers/
  rebalance_source/rebalance_target`。
- A 层领取不再扫 `peerLoads/peers` 判窃取（指令
  直达）；hybrid 不再周期 exchangeLoads 广播
  peer view + 健康判定，与骨架计划只剩一套周期
  机制；目录 tick 后不再判过载、不再调
  `maybeRebalance()`。
- 计划重算仍是周期冷路径：分组聚合只在重算时
  遍历活跃 region 上递数据，不进每 tick 热路径。

### 13.4 风险与边界

- 许可基于上一 tick 报告：过载/积压/窃取指令有
  一 tick 滞后（此前 begin 快照是当前值）。tick
  EMA 本身是平滑量，滞后一帧对预算收紧的影响
  可忽略；积压加成同理。
- 窃取指令的积压是上递的协调积压代理量（含邮箱
  积压，不只是 B 层无绑定深度）：许可只是「可窃」
  开关，B 层领取纪律仍做最终把关，不会窃到
  region 绑定任务。
- 再平衡候选选择用 C 层当前 publishLoad 快照
  做冷却/租约/迁后不更忙保护，与骨架分组负载
  口径相同但采样时刻略有差异；保护不通过时本轮
  不迁移，下一计划周期再判，不会强行迁移。
- 降级轮数按计划重算轮次计（与纯 distributed
  按负载交换轮次等价）；`recomputePlanNow` 诊断
  调用同样计一轮。
- 未编译/未压测验证前不下性能结论；需 CI 单测
  与 spark 复测确认热路径削减无回归。

## 14. hybrid 五项预防：上报 / 过期 / 震荡 / 重复 / 异常

hybrid 把决策收拢到骨架后（§13），五类风险随之
集中：上行报告过多、状态过期、策略震荡、任务重复
执行、异常被合并吞掉。本节逐项落实，纯
`distributed` 路径只受 §14.4 所有权令牌影响
（语义强化，行为不变）。

### 14.1 上报过多：合并非关键报告

`endFrame` 区分关键/非关键报告。关键报告立即接受：
首份（建基线）、过载翻转、home 变化（迁移）、
背压增量 ≥ `backpressure-surge-threshold`（默认 1，
任何新增背压都关键）、积压跨 256 drain 加成线。
非关键报告在 `report-merge-window-ms`（默认 200ms）
窗口内只聚合进 pending（积压分量/背压取 max 不
低估压力，EMA/home/序号取最新），不替换已接受
报告、不单独触发计划重算；窗口到期、关键报告到达
或计划重算时 flush。frontier/活跃时刻每 tick 照常
推进——合并的是决策输入，不是帧完成事实。
计数：`frame_reports_accepted/merged/critical`。

### 14.2 状态过期：报告序号 + 计划代号

- 上行报告带 region 级单调 `reportSeq`（生产快照
  从 1 递增）与所依据许可的 `basedOnPlanGeneration`；
  骨架丢弃序号 ≤ 已接受最大值的报告并计数
  （`frame_stale_reports_dropped`）。未编号旧构造
  （seq=0）不做序号丢弃，兼容诊断/测试注入。
- 帧许可带 `permitSeq` + `planGeneration`（§12 已有）；
  旧许可迟到 `endFrame` 被骨架丢弃
  （`frame_stale_permits_dropped`）；region 单元拒绝
  序号 ≤ 已执行许可或计划代号落后的许可
  （`distributed_stale_permits_rejected`）——phase
  本体照常跑，协调面回退本地口径，不按旧预算/水位
  执行。

### 14.3 调度震荡：滞回阈值 + 反向调整冷却

统一原则：恶化方向（收紧/降级触发/窃取开启/
再平衡首发）立即生效；反向调整（放松/降级解除/
窃取关闭/再平衡同向重复与反向指令）在
`policy-cooldown-ms`（默认 3000）冷却期内抑制并
计数（`frame_oscillation_suppressed`）。

- 全局预算等级（0 正常/1 收紧/2 严收紧）：进入
  阈值过载比例 0.25/0.5，退出阈值各低
  `policy-hysteresis-percent`（默认 7 个百分点），
  比例在阈值附近抖动不反复收紧/放松；背压至少
  收紧到 1 级。当前等级 `frame_budget_level`。
- 降级：原迟滞（触发阈值/恢复半阈值/连续轮数）
  不变，解除额外受冷却约束。
- 窃取开关：开启需对端积压达阈值，关闭需跌破
  阈值减滞回深度（阈值/4）；翻转受冷却约束，
  降级强制关闭除外（安全优先）。
- 再平衡：同方向指令冷却期内不重复下发（上一
  迁移尚未沉降），反方向指令冷却期内抑制，
  防 region 来回迁。

### 14.4 重复执行：明确任务所有权

- B 层每次领取发唯一所有权令牌（单调递增，
  `Claim.ownerToken` 与任务当前令牌比对）；
  execute/abort/requeue 令牌不符（旧凭证在重入队
  被他人重新领取后复用、已结清后复用）一律拒绝
  并计数（`task_duplicate_execution_prevented`），
  body 恰好执行一次。region 绑定任务所有权由
  regionId 决定、home 只是提交归属（§3 不变）；
  旧分配 epoch 任务领取时重入队换新令牌。
- 跨 region 消息 exactly-once 不变：幂等键
  (source,seq) 去重 + 信封状态机 CAS 单向结清
  （PREPARED→COMMITTED/ABORTED/DUPLICATE），
  同一信封重复投递不改其状态（去重误杀修复）。
- 迁移所有权转移原子性：`GlobalLoadCoordinator.
  migrate` 全程持 assignmentLock，分配表
  MIGRATING→源摘除→目标接入（单元 home/epoch
  同步）→ACTIVE 同一临界区完成，任一时刻 region
  只归属一个自治调度器；已领取任务令牌不受迁移
  影响，未领取旧 epoch 任务重入队。

### 14.5 异常无法上递：独立异常通道

异常不走报告合并：`UnifiedFrameSkeleton.
reportException(regionId, kind)` 独立通道立即计数
（`frame_exceptions_reported`），不受合并窗口/
报告序号影响，通道本身永不抛异常。来源：phase
本体异常（目录捕获后原样上抛）、邮箱 commit、
本地任务、B 层任务、租约冲突（单元经目录注入的
回调直达骨架；纯 distributed 下同样计数）。
region 在 `exception-window-ms`（默认 10s）内
异常达 `exception-isolation-threshold`（默认 3）
则隔离 `exception-isolation-ms`（默认 30s）：
许可协调预算收紧到下限 16、LOW/unbound/窃取
关闭，phase 本体照常；隔离期内新异常延长隔离，
到期自动解除。计数 `frame_exception_isolations/
frame_isolated_regions`，单元侧
`distributed_exceptions_reported`。

### 14.6 配置与测试

新配置键（§6 表）：`report-merge-window-ms`、
`backpressure-surge-threshold`、`policy-cooldown-ms`、
`policy-hysteresis-percent`、
`exception-isolation-threshold`、`exception-window-ms`、
`exception-isolation-ms`，目录注入骨架 `Params`。
单测：骨架合并/关键立即、序号与旧许可丢弃、异常
隔离与到期、再平衡重复抑制，预算/窃取/降级冷却
语义更新既有用例；hybrid phase 异常上递隔离、
单元过期许可拒绝；B 层所有权令牌恰好一次。

风险：合并窗口内许可基于至多 200ms 前的已接受
报告（关键变化立即穿透，积压取 max 不低估）；
冷却期内预算放松/降级解除最长延迟 3s（恶化方向
不受影响）；异常隔离收紧协调面可能让邮箱积压
在隔离期增长（drain 下限 16 保底、到期恢复）；
未编译/未压测前不下性能结论，需 CI 单测与
spark 复测。
