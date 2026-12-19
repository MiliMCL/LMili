# Nexus 安全模型

## 威胁模型

客户端被视为不可信：帧可能损坏、重放、伪造能力位或试图耗尽服务端内存/CPU。服务端是全部状态与结果的唯一权威，协议层的任何异常都不允许传播到网络线程或区域 tick 而影响宿主稳定性。所有校验在服务端本地完成，不依赖客户端自报的版本、能力或身份；区块预测用的 `CHUNK_POSITION` 位置上报同样只作参考锚点，必须通过新鲜度（≤2s）与水平偏差（≤80 格）校验才采信，速度一律取服务端权威值。

## 协议锁定

Exact Protocol Lock 贯穿三层：HELLO 的 `major` 必须精确等于 `PROTOCOL_MAJOR`（当前 2），次版本差异不拒绝但按同一布局解析；帧头版本字节必须等于主版本；未知线类型 id 直接拒绝。主版本不匹配不会降级解析，而是返回 `Welcome.reject(REJECT_VERSION)` 或 `ERROR(UNSUPPORTED_VERSION)`。能力集合保留原始位并检测未知位，只有已定义的九个位参与服务语义。握手阶段交换 `maxMessageBytes` 与随机 `clientNonce`/`sessionId`：重组上限取双方较小值，随机标识只用于日志关联与会话追踪，不构成凭据，不能据此授权任何操作。

## 默认拒绝

会话建立后处于未握手状态，此时只接受 HELLO 与 PING，其它消息一律 `ERROR(NOT_HANDSHAKED)`。每个服务另需能力位：计算、区块智能、媒体分别要求 bit0/bit1/bit2；事件、通知、资源包、透传分别要求 bit4/bit5/bit6/bit7，渲染要求 bit8（bit3 为传输特性 fragmentation），缺失即 `FORBIDDEN`。模块级开关（`nexus.enabled`、`media_enabled`、`chunk_prediction_enabled`、`event_enabled`、`notify_enabled`、`resource_pack_enabled`、`passthrough_enabled`、`render_enabled`）任一关闭时对应服务整体拒绝——其中后四个开关此前只有声明、没有消费方，现已在各服务的入站处理与出站发送入口强制判定（入站回 `FORBIDDEN`，出站返回 `DISABLED`/失败），渲染协作同样如此；与本文描述一致。渲染链路只下发插件登记过的内容 id 与种类，不传输模型或纹理数据，故不引入新的大体量下行面；单帧仍受 `MAX_FRAME_PAYLOAD` 与重组上限约束。诊断命令 `/nexusdiag` 需要权限节点 `mili.admin.nexus`，且只读不修改运行时状态。

## 资源耗尽防护

| 攻击面 | 对策 |
| --- | --- |
| 超长帧 | 单帧载荷 ≤ 16 KiB，解码前做长度与剩余量校验 |
| 超大重组消息 | 重组后 ≤ 256 KiB，分片数 ≤ 64 |
| 未完成重组堆积 | 单会话 30 秒超时；全局 128 个未完成会话上限，超出淘汰最旧 |
| 持续高速入站 | 每会话字节桶（默认 262144 B/s、突发 65536 B），超限丢弃并计数 |
| 出站放大 | 逐帧字节桶，超限直接丢弃并计 `framesDropped`，不排队堆积 |
| 计算滥用 | 任务白名单 + 输入长度上限（默认 64 KiB）+ 全局在途信号量（默认 8） |
| 伪造任务/反射加载 | 任务只能由代码显式注册，无反射或类名加载路径 |
| 事件/透传滥用 | 单帧载荷上限 + 每会话字节桶；单个处理器异常被隔离，不影响其他处理器 |
| 资源包状态错乱 | 描述符 id/url 非空校验 + 每玩家追踪槽位上限（默认 8），超出拒绝下发 |

## 异常隔离

`NexusTransport.handleInbound` 是唯一入站门面：管理器未装载或未启用时返回 false，把包交回 Paper 正常分发；接管后若处理抛出 `Throwable`，记录警告并返回 true，保证协议层异常被吞在协议层，网络线程不中断。会话清理只依据连接状态：玩家死亡（respawn 前 `isAlive()` 为 false）不会被误判为下线，否则复活后客户端会被当作新会话而持续收到 NOT_HANDSHAKED。区块预测回调内部对单区块标记失败只做 debug 记录；`NexusChunkIntelligence.onRegionTick` 整体 try/catch，预测失败不影响区域 tick。

## 信任边界与传输

出站统一经 `ClientboundCustomPayloadPacket(NexusPayload)` 发送（类型由核心补丁登记进官方 `custom_payload` 类型表），不注册插件消息通道，因此不会被当作普通插件消息被其它组件截获或伪造。入站频道匹配既比较标识字符串也校验 `NexusPayload` 载体类型。客户端发来的 ACK、状态查询不改变服务端权威状态，只更新对应追踪器；计算结果即使来自缓存也标注 `cached` 标志，调用方可据此审计。

## 已知边界

客户端 Mod 本身不承担鉴权：任何能连上服务端的客户端都可以发送 HELLO。生产部署应通过服务端防火墙/代理限制来源，或在握手中引入额外凭证（当前版本未实现，属明确的未来扩展点，而非已实现特性）。
