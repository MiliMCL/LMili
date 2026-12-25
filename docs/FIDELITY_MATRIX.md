# Region 内并行：保真契约矩阵（Fidelity Matrix）

> 本文档是 LMili 对用户的**行为契约**：region 内 chunk / 实体 / 自然生成并行恒开
> （没有模式开关），哪些场景与 Folia 原版语义一致、哪些场景存在可观察差异。
> 所有条目都给出机制层面的原因，而不是承诺。
>
> 适用版本：26.3-R0.1 及以上

---

## 一、定位

LMili 是**region 内并行的服务端**：在 Folia「region 之间并行」之上，允许单个
region 内多个 chunk 同时处于 tick 过程中，换取吞吐上限。region 之间的并行语义
与 Folia 一致；全部差异都在单个 region 内部。

## 二、机制差异的根源

region 的 chunk 被切成多个 slice（自适应大小，目标 2–4ms/slice），多个 slice
同时在不同线程执行。**不同 slice 中的 chunk 之间没有全局时序保证**；同一 slice
内的 chunk 仍然按序执行。chunk 数低于 `parallelism-threshold` 的小 region、
以及连续零完成被临时降级的 region，会走单 slice 路径（内部安全回退，
不是可配置的模式）。

## 三、契约矩阵

图例：✅ 与 Folia 一致 · ⚠️ 可能出现可观察差异 · ❓ 理论上一致但强烈建议实测定案

| # | 场景 | 并行恒开 | 机制说明 |
|---|------|:--------:|----------|
| 1 | 单 chunk 内的方块更新 / 红石电路 | ✅ | chunk 内逻辑不拆分 |
| 2 | **跨 chunk 红石信号同步**（同 region） | ⚠️ | 两个 chunk 可能同时 tick；信号到达顺序不再由 chunk 序唯一决定 |
| 3 | **跨 chunk 容器/漏斗物品流**（同 region） | ⚠️ | 同上：两侧 chunk 可能并发读写同一批容器边界 |
| 4 | 同 chunk 实体 AI / 移动 / 碰撞 | ✅ | 实体 tick 不经过 chunk 并行路径，仍在 region 维度调度 |
| 5 | **跨 chunk 实体交互**（同 region，如投射物命中邻 chunk） | ⚠️ | 目标 chunk 可能正处于另一 slice 的 tick 中 |
| 6 | 跨 region 交互（实体传送 / 伤害 / 方块访问） | ✅ | 两侧都沿用 Folia 的跨区消息/所有权机制 |
| 7 | 计划刻（scheduled tick）顺序 | ⚠️ | 同 chunk 内保序；跨 chunk 的计划刻触发顺序可能交错 |
| 8 | 世界保存 / 区块卸载时序 | ✅ | 保存走 IO/flusher 路径，不依赖 chunk tick 顺序 |
| 9 | `Random` / 世界种子相关的生成结果 | ⚠️ | 若算法依赖"邻 chunk 先行"的隐式顺序（罕见），结果可能不同 |
| 10 | 插件通过 Bukkit API 观察到的 tick 顺序 | ⚠️ | 插件若假设"region 内 chunk 串行"（Folia 文档未承诺但事实成立），行为会变 |
| 11 | TPS / MSPT 表现 | 通常更优 | 收益场景：单个 region 聚集 32+ chunk 的高密度主世界 |
| 12 | `async-catcher` 触发概率 | 无差异 | 由 AsyncCatcherManager 引用计数保护 |

## 四、选择建议

| 服务器类型 | 建议 | 理由 |
|-----------|------|------|
| 生电 / 红石机器阵列 / 技术服 | 先实测再决定 | 场景 2/3/7 是这类服务器的核心玩法，不值得为吞吐冒险 |
| 大型生存服（主世界高密度建筑） | 适合 | 收益最大；场景 2/3 的差异对普通玩法几乎不可感知 |
| 空岛 / 小区域服 | 适合 | chunk 数低于 `parallelism-threshold`(4) 时走单 slice 路径 |
| 插件重度依赖 tick 顺序 | 先实测再决定 | 场景 10：插件假设不可控，保真优先 |

## 五、与 chunk 并行无关的差异（诚实声明）

以下差异与 region 内并行无关、但需要知晓：

1. **执行线程不同**：Folia 在 region 独占线程上执行 tick；LMili 在共享 worker 池的
   worker 线程上执行（`AsyncCatcherManager` 引用计数保证等价性）。
2. **chunk tick 之间可插入 DAG 节点**：依赖图调度的辅助节点可能穿插在 slice 执行之间，
   但不改变 chunk 之间的相对顺序。
3. **超时语义**：单 tick 超过 4s（`TICK_TIMEOUT_MS`）判超时进入 DRAINING——与 Folia
   watchdog 行为对齐，但触发时的诊断信息不同。

## 六、如何验证你关心的场景

不要只看本文档。用 `docs/BENCHMARK_METHODOLOGY.md` 的方法，把你的关键机器
（红石阵列 / 漏斗链）在 LMili 与 Folia 原版下各跑 30 分钟，对比事件序号与输出。
契约的正确边界最终由实测划定，本文档只负责告诉你差异**可能**出现在哪里。
