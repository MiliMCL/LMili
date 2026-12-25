# Nexus 媒体播放控制

## 目标与作用域

服务端下发音乐控制指令，客户端解码为音频输出。指令集覆盖 Play、Stop、Pause、Resume、Volume、Loop、Seek，另有客户端回执 Feedback 与服务端状态广播。作用域 `MediaScope` 决定一条指令影响谁：SELF 只发给发起者；WORLD 发给同一 level 的其它已握手会话（发起者本人除外）；REGION 以发起者为圆心、按 chunk 半径做方形（切比雪夫）判定，半径夹在 `[1,32]`。

## 状态机

每个玩家一个 `MediaSessionState`，轨道状态字段为 trackId、resourceId、scope、volume、loop、playing、paused、positionMs、updatedAtMillis、failed、errorMessage、regionRadiusChunks。方法均同步：start 创建轨道（重复 id 报错，轨道数上限默认 32）；pause/resume 要求处于 playing；seek 要求 positionMs 非负且轨道在播放；setVolume/setLoop 更新字段。stop 取出并移除轨道后返回移除前状态，因此"停止并清理"是原子的。

Feedback 把轨道标记为 failed 并停止播放；此后对该轨道的播放控制会因 requirePlaying 失败而被拒，错误消息由 FeedbackCode 映射：MISSING_RESOURCE → "missing resource"、DECODE_ERROR → "decode error"、UNSUPPORTED_FORMAT → "unsupported format"、PLAYBACK_ERROR → "playback error"。反馈丢失不惩罚客户端（解码失败静默忽略），而缺失资源会计数并记 info 日志，供运营定位资源包问题。

## 线格式

| 消息 | 字段 |
| --- | --- |
| MEDIA_PLAY | utf trackId(≤64) \| utf resourceId(≤128) \| byte scope \| float volume \| byte loop \| int startMs \| int regionRadiusChunks |
| MEDIA_STOP / PAUSE / RESUME | utf trackId |
| MEDIA_VOLUME | utf trackId \| float volume |
| MEDIA_LOOP | utf trackId \| byte loop |
| MEDIA_SEEK | utf trackId \| int positionMs |
| MEDIA_FEEDBACK | utf trackId \| byte code |
| MEDIA_STATE | utf trackId \| utf resourceId \| byte scope \| float volume \| byte loop \| byte flags(bit0=loop,bit1=playing,bit2=paused) \| int positionMs \| byte failed \| utf errorMessage |

FeedbackCode：UNKNOWN=0、MISSING_RESOURCE=1、DECODE_ERROR=2、UNSUPPORTED_FORMAT=3、PLAYBACK_ERROR=4。

## 广播时序

指令的状态变化先落在发起者的会话状态上，再按**变更前**从轨道捕获的作用域广播（缺省 SELF、半径缺省 8）——这样 Stop 也能把"已停止"的正确作用域发给原本应收到该轨道的其他会话，而不会因为轨道已被移除而丢失上下文。发送失败仅 debug 记录，成功计 broadcasts。

## 守卫与生命周期

服务级开关为 `media_enabled`（默认 true）；缺少 bit2 能力或未握手会话的控制消息返回 FORBIDDEN。非法负载或状态机冲突返回 INVALID_REQUEST 并计 rejections。玩家退出调用 clearSession（移除并清空），shutdown 遍历清空所有会话。指标：states、tracks、commands、broadcasts、missingResources、rejected。

## 配置项

| 配置 | 默认 | 范围 | 含义 |
| --- | --- | --- | --- |
| `media_enabled` | true | — | 媒体服务总开关 |
| `media_max_tracks_per_player` | 32 | 1–64 | 每会话轨道上限 |
