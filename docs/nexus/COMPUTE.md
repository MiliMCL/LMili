# Nexus 共享计算服务

## 目标与边界

客户端把计算请求发给服务端，服务端在本地白名单任务上执行并返回强类型结果。这样可复用的纯计算（哈希、压缩等）不必在每个客户端 Mod 里各实现一份，也避免把服务端内部逻辑暴露给不可信客户端。客户端永远拿不到任务实现本身，只能按 id 提交输入。

## 任务模型

任务由代码显式注册进 `ComputeTaskRegistry.withBuiltins()`，没有反射加载或类名解析路径。当前内置三个任务，`implVersion` 均为 1、可见性均为 GLOBAL：`nexus.compute.sha256-hex`（SHA-256 十六进制）、`nexus.compute.fnv1a-64-hex`（FNV-1a 64 位十六进制，offset basis `0xcbf29ce484222325`、prime `0x100000001b3`）、`nexus.compute.zstd-compress`（zstd level 3）。默认输入上限 64 KiB，zstd 任务保持同一上限。任务 id 缺失或未注册分别返回 `INVALID_REQUEST` / `UNKNOWN_TASK`。

## 请求与结果

线格式：`ComputeSubmit = utf taskId | int worldVersion | byte visibility(0=self,1=global) | int inputLength | bytes input`；`ComputeResult = int status | int implVersion | byte flags(bit0=cached) | int resultLength | bytes result | utf message`；`ComputeCancel = int requestId`。`worldVersion` 编码时夹到 `[0, Integer.MAX_VALUE]`，解码按无符号 32 位读取。状态码：OK=0、ERROR=1、BUSY=2、TIMEOUT=3、CANCELLED=4、UNKNOWN_TASK=5、INVALID_REQUEST=6、FORBIDDEN=7。失败结果的 `implVersion=0`、`cached=false`、`result` 为空。

## 缓存键

缓存条目键为五元组：`taskId`、`implVersion`、`inputHash`、`worldVersion`、`domain`。输入哈希使用 SHA-256（`InputHasher`，null 视为空数组），因此不同实现版本、不同世界版本、不同可见域的相同输入不会互相污染。`domain` 取 `global` 或 `player:<uuid>`：当请求声明 personal 或任务自身可见性为 SELF 时进入个人域，否则进入全局域。键构造强制校验非空与非负版本。

## TTL / LRU / 单飞 / 取消

`TtlLruCache` 是同步的、access-order 的 LRU，TTL 惰性过期（get/put/purge 时检查，无后台线程）。统计含 hits、misses、puts、evictions、expirations、purges、size。命中时直接返回 `ok(..., cached=true)`，不重复执行。

同一按键的并发请求走单飞：第一个请求占用键并执行，后续请求挂到同一 Future 的 `whenComplete` 上，计数 `singleFlightJoins`；即使发生 putIfAbsent 竞态也会合并。全局在途数量由 `Semaphore(computeMaxInFlight)` 限制，获取失败即返回 BUSY 并计入 `busy`。执行体注册超时看门狗（默认 5000 ms），超时后 CAS 完成并释放许可；迟到结果会被丢弃且不写缓存。`cancel(int)` 只对未完成请求调用 `Future.cancel(false)`，成功才计 `cancels`；取消异常在结果归类中计 CANCELLED，但不再重复累加取消计数。

## 统计与诊断

引擎统计字段顺序：submits、cacheHits、singleFlightJoins、busy、timeouts、failures、oks、cancels、inFlight、pendingRequests。`/nexusdiag` 会打印其中摘要，便于判断缓存命中率与背压情况。

## 配置项

| 配置 | 默认 | 范围 | 含义 |
| --- | --- | --- | --- |
| `compute_max_in_flight` | 8 | 1–64 | 在途信号量上限 |
| `compute_cache_size` | 1024 | 16–65536 | LRU 容量 |
| `compute_cache_ttl_seconds` | 300 | 1–86400 | TTL |
| `compute_timeout_ms` | 5000 | 100–60000 | 看门狗超时 |
