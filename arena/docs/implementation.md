# Arena 的实现与接入

```mermaid
flowchart LR
    S[选曲与演奏] <--> G[ArenaGame]
    G <--> A[ArenaApi]
    A --> L[0.8.8 进程内回调]
    A --> C[0.8.9 游戏端代理]
    C <--> W[IR Worker]
    L --> R[ArenaRequest]
    W --> R
    R -.-> B[接入者提供的房间服务]
```

图中两条版本分支按宿主选择。编译时将 shared 和对应版本目录一起加入自有 IR 工程。

## 0.8.8

登录成功后调用 `InProcess.onLogin(this, player, session)`。其中 player 为 IRPlayerData，session 为绑定当前身份的 ArenaRequest。退出或登录失效时调用 `InProcess.onLogout(this)`，保持 owner 对象一致，避免旧会话清理新绑定。登录、凭据存储和传输由接入者处理。

## 0.8.9

在自有 IR 实现的静态初始化阶段调用一次 `ArenaChannel.attach(irName)`。名称须与 IR 配置匹配。入口检查调用栈，避免在 IRWorkerMain 中重复挂载界面。WorkerBootstrap 等待 libGDX 应用启动，在游戏线程查找对应的 IRStatus，安装通知面板和游戏逻辑。该检查依赖宿主内部实现，升级时需要复核。

游戏端通过 IRConnection 的 getVersionInfo(String) 传递带前缀的 JSON。**这是自定义 IR 两端约定的复用方式，宿主没有为该消息定义通用 Arena 接口。** Worker 侧在原方法内按以下逻辑分流。

```java
if (value != null && value.startsWith(ArenaChannel.PREFIX)) {
    IRVersionInfo reply = ArenaChannel.handle(value, authenticatedPlayerId, session);
    // 使用当前 IR 的成功响应封装 reply，异常走失败响应。
}
// 其他输入保持原有版本查询逻辑。
```

上面仅示意分流位置。实现时需在成功和异常分支直接返回。Worker 从已登录会话获取身份，核对消息中的 player，限制帧长为 16384 个 Java 字符单元，检查动作白名单和 body 类型。版本字段携带前缀，message 承载状态码和数据。前缀本身没有认证能力。服务端仍需检查成员资格、轮次、选曲权和分数范围。

## 房间约定

ArenaRequest.post 的第一个参数为动作名，第二个参数为 JSON 对象。成功时返回完整快照。传输实现应设置超时，连接失败抛出 IOException，业务拒绝可用 ArenaRequest.Failure 返回状态码。诊断信息应避免携带凭据。

| 动作 | 请求字段 | 作用 |
| --- | --- | --- |
| join / state / leave | 空对象 | 入房、查询、退房。退房响应的 members 中移除自己 |
| pick | round_id, sha256, title | 选定本轮谱面 |
| ready | round_id, sha256 | 已加载匹配的本地谱面 |
| score / finish | round_id, exscore | 实时分数或最终分数 |
| dnf | round_id | 中断演奏 |

快照包含 self_id、round_id、picker_id、server_time_ms、phase、chart、start_at_ms 和 members。时间单位为毫秒。成员包含 id、name、ready、finished、dnf 和非负整数 exscore。客户端最多接受 8 名成员，拒绝重复 ID。测试中的 [内存房间](../tests/arena/RoomTest.java) 可作为最小数据样例。

- picking 阶段 chart 为空，loading 起必须提供 sha256 和 title。
- countdown 和 playing 阶段提供整数 start_at_ms，其余阶段留空。
- 结算使用成员的 finished 和 dnf 字段。服务端负责汇总结果并切换 round_id 和 picker_id。

## 游戏线程和后台任务

ArenaHost 封装选曲栏、消息显示和反射访问。ArenaGame 将 ContainerBar 加入选曲界面，观察待执行的播放操作，用本地谱面库匹配哈希。游戏内部字段发生变化时，先检查 MusicSelector.play 和选曲栏接口。文件夹本身无需专用皮肤。

ArenaApi 用单个后台执行器串行处理请求，游戏线程读取已校验的快照。通常每 700 毫秒查询一次，加载和倒计时阶段缩短到 200 毫秒，演奏中约 400 毫秒，分数请求后约 500 毫秒。请求往返时间的中点用于估算房间时钟。客户端通过 TIMER_READY 调整起跑时机，迟到时不跳转音频。

演奏中约每 350 毫秒检查一次分数增长，约每 180 毫秒刷新显示。实时样本失败时等待后续分数。终局请求回包丢失时先查询状态，只有同一轮仍待结算才重发。服务端也应按玩家和轮次保证重复提交不会重复计分。该机制无法独立验证客户端分数的真实性。
