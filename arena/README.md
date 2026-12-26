# beatoraja Arena

面向 beatoraja 0.8.8 和 0.8.9 的 Arena 客户端参考实现。两个玩家各自加载本地谱面，客户端通过房间快照协调选曲、准备和开局，并在演奏中显示对方的 EX SCORE 与分差。

**发布范围**　这里提供游戏内逻辑、两种 IR 接入示例和离线测试。附带可独立运行的本机直连示例。在游戏中使用仍需接入宿主入口和会话生命周期。直接复制这些文件到游戏的 ir 目录无法启用联机。

| 宿主 | 编译目标 | 接入方式 |
| --- | --- | --- |
| 0.8.8 | Java 8 | 登录成功后在游戏进程内安装 Arena，退出登录时解除绑定 |
| 0.8.9 | Java 17 | 游戏进程负责界面，IR Worker 持有会话，双方通过自定义消息桥交互 |

## 无专服直连实验

[直连说明与复现步骤](docs/direct.md) · [房主适配](direct/host.py) · [Java 直连适配](direct/arena/DirectRequest.java)

房主进程内置房间逻辑，另一端使用 ArenaApi 通过本机 TCP 连接。无需网站登录、数据库、独立房间服务或第三方中继。用下方离线验证命令加上 `--direct` 即可额外运行双进程演示。双方操作由脚本驱动，当前仅支持本机回环。

## 游戏流程

1. 在选曲界面按 Ctrl+J 加入房间，按 Ctrl+L 离开。
2. 至少两人入房后，持有选曲权的玩家在普通曲库确认谱面。插件将这次操作转换为选曲请求。
3. 双方进入 Arena 文件夹，确认本地 SHA-256 匹配的谱面。玩家可以分别使用 RANDOM、MIRROR 等配置。
4. 各客户端加载完成后上报准备状态，按房间时间放行演奏。音频、判定和成绩计算均由本地播放器负责。
5. 演奏中交换 EX SCORE，结束或中断时提交本轮状态。下一轮选曲权由房间服务决定。

## 离线验证

使用 JDK 21 和 Python 3，将自备的对应宿主完整 JAR 放在仓库外。确保 java 和 javac 来自同一 JDK。可只传其中一个参数。

```sh
python3 verify.py --legacy ../beatoraja-0.8.8.jar --modern ../beatoraja-0.8.9.jar
```

脚本先对照 verify.py 中记录的两份测试宿主 SHA-256，再在临时目录编译和运行测试。其他构建即使版本号相同，也可能因文件不同而停止。摘要仅用于复现实验环境。

- RoomTest 检查选曲器的部分成员，并用内存房间模拟入房、选曲、准备、开局、更新分数、丢失结算回包和退房。
- ChannelTest 仅在 0.8.9 下运行，检查 Worker 消息处理函数对合法请求和异常输入的处理。

默认测试不会启动游戏窗口、真实 Worker 或网络服务。图形界面、实际按键、双机联机和跨播放器实战需要单独验证。

## 源码导航

- [游戏内逻辑](shared/arena/ArenaGame.java) 和 [宿主适配](shared/arena/ArenaHost.java)
- [房间状态与重试](shared/arena/ArenaApi.java) 和 [请求接口](shared/arena/ArenaRequest.java)
- [0.8.8 接入](legacy/arena/InProcess.java) 和 [0.8.9 消息桥](modern/arena/ArenaChannel.java)
- [实现说明与接入约定](docs/implementation.md)

本仓库未包含部署配置、登录实现、线上排名、其他联机协议、宿主二进制、谱面或用户数据。

Built with OpenAI Codex.
