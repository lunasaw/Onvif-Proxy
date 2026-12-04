# 独立验收

- Maven 两模块编译和打包通过，目标 Java 17，云端本轮实测 JDK 21.0.9。
- 独立 Java Client / Server 进程验证 UDP 单播发现、设备时间和能力、主辅码流、WS-Security 正反例。
- 独立进程验证云台绝对/相对/连续移动、停止后位置保持、预置位增删与调用；PullPoint 模拟事件订阅、拉取、续期和退订通过。
- ZLMediaKit a962dde 配合 FFmpeg 合成素材，主码流 640×360、辅码流 320×180、外部录制文件回放 352×288，分别实际解码 12 帧。回放不是用直播窗口替代，设备主动录制和时间段搜索未实现。
- [逐项能力边界](parity-matrix.md)，[压测和内存报告](reports/load-and-memory.md)，[媒体原始结果](reports/media.json)，[控制原始结果](reports/control.json)。

未验实体摄像头、厂商认证兼容和 LAN 组播。不是 ONVIF 认证。未接入或部署到 Voglander。
