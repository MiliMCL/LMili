# Nexus 插件 API

Nexus 不仅服务自带客户端 Mod，也通过 `lmili-api` 向 LMili 插件开放：插件只依赖 `io.github.xucy10:lmili-api`，不需要引用任何 Minecraft/Folia 类型，也不需要让安装自己 Mod 的玩家才能使用。入口是 `fun.bm.mili.lmili.api.nexus.Nexus`。

## 可用性与降级

```java
NexusApi nexus = Nexus.get();
if (nexus == null || !nexus.isAvailable()) {
    return; // Nexus 未启用：按无协同能力降级
}
```

`Nexus.get()` 在 Nexus 组件未启动或配置 `nexus.enabled=false` 时返回 `null`，不抛异常。门面由 `NexusManager.start()` 装配、`shutdown()` 卸载；子门面每次调用都会检查会话与能力，不会返回半初始化状态。

## 子门面

| 门面 | 方法 | 说明 |
| --- | --- | --- |
| `compute()` | `submit` / `submitPersonal` | 共享计算任务，返回 `CompletableFuture<NexusComputeResult>`；个人域按 UUID 隔离缓存键 |
| `media()` | `play` / `stop` / `pause` / `resume` / `volume` / `loop` / `seek` | 向指定玩家下发媒体控制命令；作用域常量 `MediaScope.SELF/WORLD/REGION` |
| `chunks()` | `statusOf` | 只读查询三态追踪快照（requested/generated/acked/pending/hitRate/subscribed） |
| `events()` | `subscribe` / `unsubscribeAll` | 订阅客户端上报的结构化事件，返回可关闭句柄 |
| `notifications()` | `send` / `broadcast` | 结构化通知（TITLE/SUBTITLE/ACTIONBAR/CHAT/TOAST），返回投递结果枚举 |
| `resourcePacks()` | `push` / `onResult` / `stateOf` | 下发资源包描述符并接收最终结果回调 |
| `passthrough()` | `register` / `unregisterAll` / `send` | 自定义 channel 的双向字节通道 |

`NexusApi.NexusSubscription` 一律 `AutoCloseable`，插件卸载时应关闭；也可以使用 `unsubscribeAll(token)` 按宿主批量清理。

## 线程模型

API 不做隐式线程切换：回调与 Future 完成在调用线程（入站网络线程或提交线程）。事件处理器必须自身线程安全、不得阻塞；需要访问 Bukkit/世界状态时，处理器内部应通过 `Mili.scheduler()` 转移。服务端对单个处理器的异常做隔离，只记 debug 并计数，不影响其他处理器与协议层。

## 事件

客户端事件由客户端 Mod 按插件约定上报（字段 `type | flags | data`）。事件声明 `FLAG_REPLY_REQUESTED` 时服务端会回一条 `EVENT_RECEIPT`。演示事件 `nexus.demo.event` 随握手自动发送，便于验证链路。

## 通知

`kind` 决定客户端呈现方式：`TITLE`/`SUBTITLE`/`ACTIONBAR` 由客户端渲染到原版 HUD；`CHAT`/`TOAST` 当前只记 debug（客户端不伪造聊天栏输出）。是否显示、如何显示由客户端决定，服务端只保证投递与计数。

## 资源包协同

`push` 只携带元数据（id/url/sha1/size/required/prompt），实际下载仍走原版资源包流程。客户端收到后回执最终结果；插件用 `onResult` 观察结果，用 `stateOf` 读取权威状态。每玩家并发追踪上限由 `resource_pack_max_packs_per_player` 控制。

## 透传

`channel` 是插件自定义路由键；载荷上限 32 KiB，超出在编码前即被拒绝。未注册处理器的通道只记 debug，不回错误。

## 配置开关

`event_enabled`、`notify_enabled`、`resource_pack_enabled`、`passthrough_enabled` 可分别关闭对应服务；关闭后入站消息返回 `FORBIDDEN`，插件 API 返回失败枚举/`false`。

## 安全边界

插件 API 不引入新的信任边界：它与服务端同进程、同一权限上下文，下行仍需会话已握手且协商了对应能力位。客户端 Mod 不承担鉴权，部署仍应通过网络层限制来源。事件/透传处理器只能来自已注册的 LMili 插件，不接受任意字节码注入。
