# 无专服直连实验

房主负责维护唯一一份房间状态。房主进程退出后房间结束，无需另行部署对战服务器。

```mermaid
flowchart LR
    subgraph H[房主进程]
        A[脚本或本地助手] --> B[Host.call]
        B --> R[Room]
        C[Host.serve] <--> R
    end
    subgraph J[Java 进程]
        D[DirectPeer] --> E[ArenaApi]
        E <--> F[DirectRequest]
    end
    F <-->|本机 TCP| C
```

## 复现

使用 Python 3.9 或更新版本、JDK 21 和 README 指定的宿主 JAR。在仓库根目录运行，可按需去掉其中一个版本参数。

```sh
python3 -B verify.py --direct --legacy ../beatoraja-0.8.8.jar --modern ../beatoraja-0.8.9.jar
```

每个版本先运行原有测试，再启动一次演示。看到 Direct OK 表示该版本的以下流程已通过。

1. Python 房主加入，系统分配临时回环端口。启动 Java 子进程后，访客通过 TCP 加入。
2. 房主选择合成谱面标识。访客核对哈希，双方准备，房主生成四秒倒计时。
3. Java 上报 EX 2。房主读到后以 EX 0 结束。Java 读到房主已完成，再以 EX 3 结束。
4. 房间切换轮次，Java 验证选曲权并选择下一首。房主取消并退房，访客确认轮次变化后退出。
5. 检查房间为空并关闭套接字。测试不会保留排名或写入玩家档案。

## 接入方式

- 房主创建一个 [Host](../direct/host.py)，本地操作调用 Host.call，后台线程对唯一的访客连接调用 Host.serve。两条路径都进入同一个带锁的 [Room](../direct/room.py)。Host.call 返回快照，接入游戏时由助手自行将开始时刻换算成本地计时。
- 访客参考 [DirectPeer](../direct/arena/DirectPeer.java)，把 DirectRequest 作为 ArenaRequest 传给 ArenaApi。先关闭 ArenaApi，再关闭连接。示例绕过 IR 登录，0.8.9 测试也直接调用 ArenaApi，未经过真实 IR Worker。
- 每条消息为一行 UTF-8 JSON。请求例如 `{"action":"join","data":{}}`。成功返回[完整快照](implementation.md)，参数错误返回 `{"error":400}`，状态冲突返回 `{"error":409}`。身份由房主按连接分配，访客不能指定其他玩家身份。
- 房主和访客固定使用临时编号 1、2。房间只接收一个访客。访客断开时清理成员，所有人完成后立即轮换，上一轮分数不持久化。

## 边界

只在可信本机环境使用。临时端口没有身份认证或加密，不要向外开放或转发。本示例没有自动发现、跨网穿透、断线重连、房主迁移或反作弊机制。测试验证两个进程之间的真实 TCP 通信，分数及操作均为脚本输入。没有验证两台设备、真实演奏、图形界面或完整插件安装流程。
