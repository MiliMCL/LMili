# LMili 插件身份系统

本文描述 `lmili.json` 身份模型的真实实现：ID 规则、加载与校验、状态机、冲突处理、
运行时上下文与 `/pluginid` 命令。以当前代码为准（`PluginIdentityBootstrap`、`LmiliJsonLoader`、
`identity` 包）。

## 1. 为什么需要身份

调度要回答三个问题：任务是谁提交的、它有多少配额、它被禁用后谁来清理。Bukkit 的插件名（大小写不固定、
可重名、可被 PlugMan 随时禁用）不足以承载这些语义，所以 LMili 引入独立的身份层：
规范 ID + 元数据文件 + 注册时的状态机 + 由身份派生的调度域/配额/权限上下文。

代价是硬门槛：**没有 `lmili.json` 的插件会被禁用**。这是 26.2 起刻意收紧的策略
（早期版本允许无 `lmili.json` 的插件走 `BUKKIT_ONLY` 兜底，导致观测失效、线程碎片、配额失效）。

## 2. ID 规则（`PluginId`）

格式：`publisher.plugin`，可继续叠加 `.addon` / `.sub` 段。

- 每段匹配 `[a-z0-9][a-z0-9._-]*`；
- 至少两段；总长度 ≤ 255 UTF-8 字节；
- 不允许空段、首尾点、`..`；
- **严格小写**：`parse()` 拒绝大写，不做静默改写——不同字符串就是不同身份；
- `normalize()` / `tryNormalize()`：trim + ASCII 小写 + `_` → `-`，只服务于遗留命名映射和调度 API 未解析出 PluginId 时的兜底；它**不是准入路径**——缺 `lmili.json` 的插件仍然会被禁用。

便捷方法：`publisher()`、`isAddon()`（≥3 段）、`parentId()`（去掉最后一段）、`isChildOf(parent)`。

## 3. `lmili.json` schema（`LmiliJsonLoader`）

位置：JAR 根目录，资源路径常量 `LmiliJsonLoader.RESOURCE_PATH = "lmili.json"`。

必填：`id`、`name`、`version`、`publisher`。
可选：`type`（`plugin` 默认 / `addon`）、`parent`（addon 必填）、`dependencies`（字符串列表，注册时登记进 `DependencyDiagnostics`，可查询当前未满足的依赖；不做缺失即拒绝，避免启用顺序误伤）、
`permissions`（细粒度动作字符串列表，构建 runtime context 时授予到 `PermissionContext`，未声明为空表）、
`trust`（`UNKNOWN`/`LOCAL`/`VERIFIED`/`RESTRICTED`；声明 `VERIFIED` 不会被采纳，运行期从 `UNKNOWN` 起步）、
`schedulerDelegation`、`resourcePack`（布尔）。

解析特性：

- 内置一个最小 JSON 解析器，**畸形输入不抛异常**：`load()` 返回 `null`，`parseLenient()` 同理；
  运行时若要严格报错用 `parse()`（抛 `InvalidPluginMetadataException`）。
- `schedulerDelegation` 缺省即 `LMILI_REQUIRED`；`SchedulerDelegation.parse()` 对任何历史值
  （`BUKKIT_ONLY` / `LMILI_PREFERRED` / `LMILI` / 任意字符串）一律映射为 `LMILI_REQUIRED`。
  枚举本身现在只剩这一个值——它是「唯一调度权威」策略的落点。
- addon 的 `parent` 必须是合法 ID，但不强制等于 `id.parentId()`（由调用方决定如何使用）。

## 4. 类型与信任

`PluginType`：`PLUGIN`、`ADDON`、`LEGACY`。`LEGACY` 指没有 `lmili.json` 的旧插件——它在
26.2 下不会被真正注册，只作为禁用路径上的来源标记。

`PluginTrustLevel`：`UNKNOWN`（默认）、`LOCAL`（本地磁盘未签名）、`VERIFIED`（预留给未来的签名体系）、
`RESTRICTED`（被运维降级）。信任级别**不会**因为元数据里的声明自动升级。

`PermissionLevel`：`NONE` / `READ_ONLY` / `SCHEDULER`（ACTIVE 默认）/ `REGION_PIN`（预留）/
`ADMIN`（服务端）；`covers()` 做层级包含判断。完整 ACL 是后续阶段的事，当前这一层只是
「这个插件能不能向调度器提交任务」的门。

## 5. 状态机

两套状态，用途不同：

`LifecycleState`（引导过程里程碑）：`DISCOVERED → READING → VALIDATING → REGISTERING →
CONTEXT_BUILDING → ENABLING → ACTIVE`，失败进 `FAILED`，禁用/卸载走 `DISABLING → UNLOADED`。

`PluginStatus`（治理状态）：

| 状态 | running | canSchedule | 说明 |
| --- | --- | --- | --- |
| `DISCOVERED` | 否 | 否 | JAR 已发现，元数据未校验 |
| `LOADING` | 否 | 否 | 校验中（父级/冲突/签名） |
| `ACTIVE` | 是 | 是 | 完全载入，运行时上下文已挂 |
| `OBSERVE` | 是 | 是 | 受限模式运行，全程审计 |
| `CONFLICT` | 否 | 否 | 身份被别的插件占用 |
| `DISABLED` | 否 | 否 | 运维禁用 |
| `FAILED` | 否 | 否 | 载入失败，不会运行 |
| `UNLOADED` | 否 | 否 | 已卸载 |

`canSchedule()` 只对 `ACTIVE` / `OBSERVE` 为真；`canBePromoted()` 只对 `OBSERVE` 为真
（`CONFLICT` 必须先解决冲突才能恢复）。

> 旧文档里「冲突进 CONFLICT 然后 OBSERVE」的路径仍存在于枚举，但 26.2 的实际行为是：
> 重复 ID 时**既有条目保留状态**，冲突被记录，新来的插件标记 `CONFLICT`。

## 6. 注册流程（`PluginIdentityBootstrap`）

监听 `PluginEnableEvent` / `PluginDisableEvent`（`EventPriority.MONITOR`），并在 `install()` 时
回放所有已启用插件（幂等）。

启用路径：

1. `seenPluginNames` 去重，重复名字直接跳过。
2. 优先读 `lmili.json`；读不到 → 构造 `source = "auto-discovery (Bukkit)"` 的 LEGACY 身份。
3. 门槛校验：`source != "lmili.json"` → `enforceDisable(plugin, "missing lmili.json")`；
   `delegation != LMILI_REQUIRED` → `enforceDisable(plugin, "non-LMILI_REQUIRED delegation")`。
4. 注册身份；若返回的 ID/version 与提交的不一致 → 记冲突并返回。
5. **热重载清理**：若该 PluginId 已有运行时上下文，先 `PluginSchedulerBridge.unloadPlugin(id)` 再建新的。
6. **先 `setStatus(ACTIVE)`，再用激活后的身份构建上下文**（`PluginRuntimeContext.forIdentity`）。
   顺序很关键：调度域/配额/权限都由 `identity.status()` 派生并固化，若先用 DISCOVERED 身份建 ctx，
   插件在 `onEnable` 提交任务会被 `SecurityException: ... in status DISCOVERED cannot submit scheduler tasks` 拒绝。
7. 双索引：按 Bukkit 名字与按 PluginId 各登记一份。
8. 若声明了 `"resourcePack": true`，开一条该插件独占的资源包线程通道。
9. 回放 spark 等早于 bootstrap 注册而暂存的 capture 统计，写回 quota / observability。

禁用路径：`DISABLING` → 取消 pending 任务（`PluginSchedulerBridge`）→ `Threading.backend().evictPluginResources`
（释放 executor/池，防止反复加载无限增长）→ 丢弃待注册的指令项 → 关闭资源包通道 →
registry 置 `UNLOADED` 并注销 → 移除 Bukkit 名索引。

## 7. 冲突检测

`DefaultPluginIdentityManager.register()` 在 ID 重复时不会覆盖既有身份，而是记录
`PluginIdentityConflict`（含 incoming/existing、reason、detectedAt）。`ConflictReason` 给出具体原因。
`/pld conflicts` 列出全部冲突。

已知风险（已修）：同版本热重载时 `register()` 不再用默认 `DISCOVERED` 的新身份覆盖 slot。
按 `PluginIdentityManager#register` 契约，同 id + 同版本时既有条目原样返回，`status` /
`trustLevel` 不会被回退；首次注册仍会写入 `getAll()` 的插入序视图。

## 8. 运行时上下文

`PluginRuntimeContext` 由身份派生，包含：

- `SchedulerDomain`：优先级、最大并发、是否接受提交（addon 通过 `forAddon(id, parentId)` 继承父域）；
- `ResourceQuota`：submitted / running / queued / completed / failed / cancelled、平均执行耗时、拒绝计数；
- `PermissionContext`：权限级别；
- `ObservabilityContext`：API 请求数、调度请求数、任务创建/失败数、权限拒绝数、同步任务记录。

插件侧通过 `UnifiedSchedulerAPI.currentPluginContext()` / `LMili.getRuntimeContext(PluginId)` 获取。

## 9. `/pluginid`（别名 `/pld`）

权限根 `mili.admin.identity`。子命令：

| 子命令 | 作用 |
| --- | --- |
| `list` | 全部身份（ID、状态、版本、类型、来源），并用 Bukkit 真实启用状态校正展示 |
| `info <id>` | 名称/版本/发布者/类型/父级/状态/信任/来源/注册时间 |
| `conflicts` | 冲突清单 |
| `observe <id>` | 切到 `OBSERVE` |
| `enable <id>` | 恢复到 `ACTIVE`（上下文保留，立即生效） |
| `disable <id>` | 切到 `DISABLED` 并取消 pending 任务，上下文保留 |
| `tasks <id>` | 实时 pending 数 + 累计 submitted/completed/failed/cancelled + 调度域 |
| `status <id>` | 身份 + Bukkit 实际状态 + 生命周期/权限/调度域 + 资源配额 + observability 快照 |

`<id>` 必须是完整双段 ID（Tab 补全也只列完整 ID）；单段输入会被拒绝，或经
`PluginIdentityAutoDiscovery.resolveOrDiscover` 兜底查找（找不到就以 `DISCOVERED` 自动注册）。
`status` 在插件走 BukkitScheduler 时会额外提示「计数器只反映 LMili 跟踪的工作」。

## 10. 环境干扰排查

- 空闲时 `/pld status` 的 submitted 也会增长：周期任务自重排会计在插件名下，属正常现象。
- 若日志出现 `Task #... generated an exception` 但没有堆栈，需复现定位（历史遗留观察项）。
- `status=ACTIVE` 但插件实际不工作：先确认 `/pld status` 的 `bukkit:` 行是否为 ENABLED。
