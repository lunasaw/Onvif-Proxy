# 独立 ONVIF SDK 压测和内存报告

## 范围和配置

- Linux x86-64 回环，9 个可见逻辑 CPU；测试 JDK 21.0.9，目标 Java 17。Client / Server 各一个进程。
- 每档 20 次预热，测量 160／320／640 次顺序或并发 GetStreamUri。每档重新启动两个进程，共用一个 HTTP Client 和 CameraSession，启用 WS-Security。
- JVM 配置：-XX:ActiveProcessorCount=4 -Xms32m -Xmx256m -Xss512k。Server 启用 TCP_NODELAY，8 个工作线程，队列 64，监听 backlog 64。
- 不含视频传输，不是公网或真机容量承诺。耗时含并发等待和 SOAP 处理。RSS 从 Linux /proc 采样，包含 JVM 和 native 内存，不等于 Java 堆。

## 结果

| 并发 | 请求 | 失败 | req/s | P50 | P95 | P99 | Server 空闲 RSS | Server 峰值 RSS | Client 峰值 RSS |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 160 | 0 | 244 | 3.26 ms | 9.05 ms | 12.30 ms | 45.8 MiB | 79.9 MiB | 86.7 MiB |
| 8 | 320 | 0 | 1061 | 6.67 ms | 14.40 ms | 19.44 ms | 45.9 MiB | 88.0 MiB | 93.2 MiB |
| 32 | 640 | 0 | 1517 | 18.44 ms | 37.88 ms | 55.67 ms | 46.0 MiB | 87.0 MiB | 106.1 MiB |

初版 32 并发 84/640 失败，无 SOAP Fault，部分请求没有进服务端记录。将有界队列与 TCP accept backlog 从 16 调到 64 后，复测 640/640 成功。没有用无界队列或静默重试。

三个档位 Server 均记录 GetServices 与 GetProfiles 各一次（初始化），测量期 GetStreamUri 请求数与逻辑操作数一比一。

80 请求回环样本：P50 3.90 ms、P95 6.67 ms。32 并发结束时 Client 已用 Java 堆约 21.9 MiB；这不是堆峰值。

复现：根目录运行 mvn package，再执行 python3 scripts/load.py。

原始数据：[修前](load-before.json) · [修后](load-final.json) · [媒体](media.json) · [控制](control.json)
