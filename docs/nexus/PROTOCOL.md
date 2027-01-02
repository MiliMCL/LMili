# Nexus 协议

## 承载方式

频道标识固定为 `lmili:nexus`，使用原版 `custom_payload` 数据包与自有载体 `fun.bm.mili.nexus.protocol.NexusPayload`（`CustomPacketPayload.codec` 直接读写字节数组），不注册任何 Paper 插件消息通道。26.2 官方 `Clientbound/ServerboundCustomPayloadPacket` 的静态类型表只登记 `BrandPayload`，自定义数据会被静默丢弃，因此两端各自补了一次类型登记：服务端在核心补丁 `net/minecraft/network/protocol/common/custom/CustomPacketPayload.java` 的 `codec(fallback, types)` 中把 `NexusPayload.TYPE/CODEC` 合入返回的类型表；客户端在 Mod 初始化时调用 `PayloadTypeRegistry.clientboundPlay()/serverboundPlay().register(...)`，由 fabric-networking-api-v1 的 mixin 动态注入类型表。两处都只影响 `lmili:nexus` 一个频道，不改动其他负载行为。协议当前为主版本 2、次版本 3（2.1 新增 CHUNK_POSITION；2.2 新增事件/通知/资源包/透传四类消息与四个能力位；2.3 新增内容注册表下发与渲染预加载三条消息与 `render` 能力位，帧布局未变）；策略是 Exact Protocol Lock：主版本不等即拒绝，次版本差异仍按同一帧布局解析，不做前向兼容猜测，未知线类型 id 一律视为协议错误。

## 常量

| 常量 | 值 | 含义 |
| --- | --- | --- |
| `CHANNEL_ID` | `lmili:nexus` | 自定义负载频道 |
| `PROTOCOL_MAJOR` | 2 | 协议主版本；帧布局或语义不兼容变更必须 +1 |
| `PROTOCOL_MINOR` | 3 | 协议次版本；仅在不改变帧布局的扩展上递增（2.1 位置上报；2.2 事件/通知/资源包/透传；2.3 内容注册表/渲染预加载） |
| `PROTOCOL_VERSION` | 2 | 帧头与帧校验使用的主版本别名（等于 `PROTOCOL_MAJOR`） |
| `MAGIC` | `0x4E585301` | 帧头魔数 `'N','X','S',0x01` |
| `MAX_FRAME_PAYLOAD` | 16384 | 单帧最大载荷 |
| `MAX_FRAGMENTS` | 64 | 单逻辑消息最大分片数 |
| `MAX_REASSEMBLED_BYTES` | 262144 | 重组后逻辑消息上限（256 KiB） |
| `FRAGMENT_TIMEOUT_MS` | 30000 | 未完成重组存活上限 |
| `MAX_INCOMPLETE_PARTIALS` | 128 | 同时保留的未完成重组会话上限 |
| `SERVER_IMPLEMENTATION` | `lmili-nexus/26.2-R0.1` | Welcome/Error 回显串 |

## 帧布局（大端）

```
offset  size  field
0       4     magic
4       1     protocol version
5       1     wire type id
6       2     flags（bit0 = fragmented）
8       4     sequence id（同一逻辑消息的所有分片共享）
12      4     fragment index（0 起）
16      2     fragment total
18      4     payload length（不含头与 CRC）
22      N     payload
22+N    4     CRC32(header + payload)
```

固定头长 22 字节。解码顺序是：长度检查 → 魔数 → 协议版本 → 线类型存在性 → CRC32 → 分片语义；任一步失败返回 `Decoded(kind=ERROR)`，不抛异常到调用方。分片未收齐返回 `PENDING`；重组完成返回 `COMPLETE` 与完整逻辑负载。同一会话的 framer 非线程安全，由该会话的网络线程串行驱动。

## 线类型

| id | 名称 | 方向 | 说明 |
| --- | --- | --- | --- |
| 0x01 | HELLO | C→S | 握手请求 |
| 0x02 | WELCOME | S→C | 握手响应 |
| 0x03 | ERROR | S→C | 通用错误 |
| 0x04 | PING | C→S | 探活 |
| 0x05 | PONG | S→C | 探活应答 |
| 0x10 | COMPUTE_SUBMIT | C→S | 提交计算任务 |
| 0x11 | COMPUTE_RESULT | S→C | 任务结果 |
| 0x12 | COMPUTE_CANCEL | C→S | 取消任务 |
| 0x20 | CHUNK_SUBSCRIBE | C→S | 订阅预测/退订 |
| 0x21 | CHUNK_PREDICT_QUERY | C→S | 主动查询状态 |
| 0x22 | CHUNK_STATE_UPDATE | S→C | 状态与预测推送 |
| 0x23 | CHUNK_ACK | C→S | 客户端已接收确认 |
| 0x24 | CHUNK_POSITION | C→S | 玩家位置周期上报（float x/y/z），驱动服务端行为预测 |
| 0x30 | MEDIA_PLAY | C→S | 创建/开始轨道 |
| 0x31 | MEDIA_STOP | C→S | 停止并移除轨道 |
| 0x32 | MEDIA_PAUSE | C→S | 暂停 |
| 0x33 | MEDIA_RESUME | C→S | 恢复 |
| 0x34 | MEDIA_VOLUME | C→S | 音量 |
| 0x35 | MEDIA_LOOP | C→S | 循环开关 |
| 0x36 | MEDIA_SEEK | C→S | 跳转位置 |
| 0x37 | MEDIA_FEEDBACK | C→S | 缺失资源等回执（不广播） |
| 0x38 | MEDIA_STATE | S→C | 状态快照 |
| 0x40 | CLIENT_EVENT | C→S | 客户端结构化事件（type + flags + data） |
| 0x41 | SERVER_NOTIFY | S→C | 结构化通知（kind/title/body/icon/时长） |
| 0x42 | EVENT_RECEIPT | S→C | 事件回执（仅当事件声明 REPLY_REQUESTED） |
| 0x50 | RESOURCE_PACK_PUSH | S→C | 资源包描述符下发 |
| 0x51 | RESOURCE_PACK_PROGRESS | C→S | 下载进度回报 |
| 0x52 | RESOURCE_PACK_RESULT | C→S | 最终结果（成功/失败/拒绝/丢弃） |
| 0x60 | PASSTHROUGH | 双向 | 插件自定义通道字节帧 |
| 0x70 | REGISTRY_DELTA | S→C | 权威内容登记全量快照：`int revision | short count | (byte kind | utf id | utf displayName) * count`（kind：0=BLOCK，1=ITEM，2=BLOCK_ENTITY） |
| 0x71 | RENDER_PRELOAD | S→C | 预加载请求：`int revision | short count | (utf contentId) * count` |
| 0x72 | RENDER_ACK | C→S | 预加载回执：`byte status | int revision | utf message`（status：0=OK，1=FAILED，2=UNSUPPORTED） |

## 编码约定

所有字符串以无符号 short 长度前缀 + UTF-8 字节表示，字符数上限 256（`WireIO.MAX_STRING_CHARS`）；读取时先验证剩余长度再分配数组。整数一律大端。消息字段顺序在各记录类的 javadoc 中有权威注释（例如 `ComputeSubmit` 为 `utf taskId | int worldVersion | byte visibility | int inputLength | bytes input`）。

## 握手

客户端发送 HELLO：`short major | short minor | long capabilities | utf clientModVersion | short serviceMask | int maxMessageBytes | long clientNonce`（最小 28 字节）。服务端以主版本判定兼容性：`major == PROTOCOL_MAJOR` 即接受，`minor` 不同不拒绝；主版本不等返回 `Welcome.reject(REJECT_VERSION, ...)`，配置关闭时返回 `SERVER_DISABLED`，负载无法解析同样按 `REJECT_VERSION` 处理。`maxMessageBytes` 为客户端声明的重组上限，0 表示未声明，此时取服务端上限；非 0 时实际生效值为二者较小者。`clientNonce` 由客户端生成，用于关联诊断日志中的握手尝试。

成功响应 WELCOME：`byte status | short major | short minor | long capabilities | utf serverVersion | short serviceMask | utf message | int serverMaxMessageBytes | long sessionId`（最小 31 字节），携带实际生效能力集与服务端最终采用的重组上限；`sessionId` 是服务端为每会话生成的 64 位随机标识，客户端保存后用于断线重连与会话关联。拒绝响应使用哨兵 `-1/-1` 填充主次版本字段以区别于任何真实版本。此后会话标记为已握手，未握手会话只允许 HELLO/PING，其余一律 ERROR（fail-closed）。

## 能力协商

`CapabilitySet` 位定义：bit0 `compute`、bit1 `chunk_intelligence`、bit2 `media`、bit3 `fragmentation`、bit4 `event`、bit5 `notify`、bit6 `resource_pack`、bit7 `passthrough`、bit8 `render`。交集即生效：客户端声明了服务端不具备的能力不会导致握手失败，但对应服务不可用；`fragmentation` 仅在双方都声明时允许多分片，否则发送端强制裁剪为单帧。客户端还以粗粒度 `serviceMask` 提示服务可见性（bit0..bit7 依次对应上述八种服务，不含 fragmentation）。`render` 仅在服务端 `NexusConfig.render_enabled=true` 时由 RenderService 消费，关闭时服务端不发送任何渲染相关帧。

## 大小与生命周期上限

入站单帧受原版 serverbound custom_payload 上限约束（本实现再限制单帧载荷 16 KiB）；出站 discarded 上限 1 MiB，本实现把重组后消息限制在 256 KiB，并在握手时用 `serverMaxMessageBytes` 告知客户端该上限的最终取值。未完成重组有 30 秒超时与 128 个会话上限，超出即淘汰最旧者。入站另有每会话字节桶限流（默认 262144 B/s、突发 65536 B），超出记 `RATE_LIMITED` 并丢弃。
