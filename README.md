# ONVIF Proxy · Java 17

独立的 ONVIF 协议工程，参考 [onvif-go](https://github.com/0x524a/onvif-go) 的 Client / Server 分工。Java 原生实现，没有 Go 运行时、第三方 ONVIF SDK 或 Web 框架依赖。这个版本尚未接入 Voglander。

| 模块 | 用途 | 工作方式 |
| --- | --- | --- |
| `onvif-client` | 可嵌入 Java 的 SDK，也可作为命令行使用 | JDK HttpClient 复用连接，直接发送 ONVIF HTTP/SOAP；指定目标的 UDP 发现 |
| `onvif-server` | 可独立启动的摄像头模拟器，也提供 Java 启停接口 | JDK HTTP Server、UDP Probe 响应、Media1 主辅码流、可选 WS-Security PasswordDigest |

**没有把 ONVIF 的 Profile S/T/G 当作运行时框架引入。** 单个码流仍需要它在设备上的 Profile Token，例如 `main` 或 `sub`。这是选择码流必需的标识，不是一层额外网络调用。

## 构建

```sh
mvn package
```

可执行 JAR 位于两个模块的 target/ 下；运行已构建的 JAR 时不需要 Maven。

Maven 坐标：io.github.lunasaw:onvif-client:0.1.0-SNAPSHOT 和 io.github.lunasaw:onvif-server:0.1.0-SNAPSHOT。尚未发布 Maven Central，可先从根目录执行 mvn install 后在本机引用。

发布和自动递增版本见 [Maven 发布流程](docs/releasing.md)。

## 单独运行 Server

先让 FFmpeg、ZLM 或其他 RTSP 服务提供两路授权测试素材，再把这两个地址交给模拟器。Server 只模拟 ONVIF 控制和发现，不负责转码或转发视频。

```sh
java -jar onvif-server/target/onvif-server-0.1.0-SNAPSHOT.jar \
  --bind 127.0.0.1 --http-port 18081 --discovery-port 37020 \
  --main-rtsp rtsp://127.0.0.1:8554/live/main \
  --sub-rtsp rtsp://127.0.0.1:8554/live/sub
```

端口为 0 时由系统分配。启动输出 JSON 包含 SOAP 主入口和 UDP 端口。加 `--username lab` 后，Server 通过 `ONVIF_LAB_PASSWORD` 环境变量读取测试密码；日志不含凭证。Server 支持显式隔离网口的组播配置，但本次只验了回环单播。不要把测试设备暴露到生产网或公网。

## 单独运行 Client

```sh
java -jar onvif-client/target/onvif-client-0.1.0-SNAPSHOT.jar discover 127.0.0.1 37020
java -jar onvif-client/target/onvif-client-0.1.0-SNAPSHOT.jar inspect http://127.0.0.1:18081/onvif/device_service main
java -jar onvif-client/target/onvif-client-0.1.0-SNAPSHOT.jar uri http://127.0.0.1:18081/onvif/media_service sub
```

需要 WS-Security 时用 `ONVIF_USERNAME`、`ONVIF_PASSWORD` 环境变量，不在命令行传密码。CLI 不显示 RTSP 查询参数；SDK 返回可用于拉流的完整 URI。上层如接收用户输入，仍需限制设备目标网段；不应把 SDK 当成任意地址的 Web 代理。

## Java SDK 热路径

```java
var client = new OnvifClient(); // 整个服务复用
var session = client.open(deviceService, credentials);
var main = session.resolve("main", credentials);
var sub = session.resolve("sub", credentials);

// 已知 Media1 服务地址和 Token 时，不做任何设备初始化：
var rtsp = client.streamUri(mediaService, token, credentials);
```

`open` 用两条请求读取 Media 服务地址和码流配置；每次 `resolve` 只发一条 `GetStreamUri`。不静默重查设备信息，不缓存可能过期的 RTSP URI。设备配置变化时，由调用方重建会话。HTTP 不跟转跳，设备返回的 Media 和 RTSP 地址必须与原设备同主机。

## 验收

```sh
python3 scripts/smoke.py --zlm-bin /path/to/MediaServer
```

需要 JDK 17、Python 3、FFmpeg（libx264）和可运行的 Linux MediaServer。脚本依次启动隔离 ZLM、两路 FFmpeg 合成素材、Java Server 和 Java Client，验证 UDP 单播、WS-Security 正反例、两个 RTSP 流实际解码，并从服务端事件统计预热后的 HTTP 请求数。它不是厂商实机验收、公开网络压测或 ONVIF 认证。

本版不支持设备侧开始/停止录像、时间段搜索、Media2 或 HTTP Digest；没有把 GB28181 指令名套到 ONVIF。HTTP/SOAP 是控制面，UDP 仅用于发现，流媒体仍通过 RTSP/ZLM。

## 控制能力扩展

- `PtzClient`：读状态，绝对/相对/连续移动、停止、预置位设置、查询、调用和删除。模拟器可观察到位置和运动状态变化，不只是返回 ACK。
- `EventClient`：PullPoint 创建、取消息、续期和退订。模拟事件只出现在测试 Server，不对真实摄像头造事件。
- `RecordingClient`：通过设备声明的 Recording / Search / Replay 服务查询录像、按 UTC 时间段筛选并获取对应的 RTSP 回放 URI。模拟 Server 须配置 `--replay-rtsp`；额外配置 `--archive-start` 和 `--archive-end` 才声明 Search。可选 `--record-directory` 支持一个受限的合成流录像任务，从零录制后再查询和回放；不代替云端录像。见[归档复验](docs/reports/recording-search.md)。

按现有国标 Lab 的用途对照，非一一对应的功能、未实现的操作及扩展入口见 [对照矩阵](docs/parity-matrix.md)。

## 控制验收与压测

```sh
mvn --batch-mode verify
python3 scripts/control-smoke.py
python3 scripts/load.py
```

控制验收用独立 Client 和 Server 进程。压测在 Linux 回环网段执行，输出 1／8／32 并发的吞吐、延迟、失败计数和两个进程的 RSS。详细数据及边界见 [压测和内存报告](docs/reports/load-and-memory.md)。不把这些回环指标当作真实摄像头或跨网性能。

### Stable simulator identity (embedded Java)

The existing `OnvifServer.start(config, eventConsumer)` generates a new device identity for each instance. An embedding application can persist an identity and pass it again after a listener restart:

```java
var identity = new OnvifServer.Identity(
    UUID.fromString("f26d504e-b7d1-45cd-87c2-eccab7b9054c"), "some-lab-camera-1");
var camera = OnvifServer.start(config, identity, eventConsumer);
```

The UUID is advertised in WS-Discovery's endpoint reference and the serial in
`GetDeviceInformation`. Use a unique UUID and serial for each logical camera.

### Shared transport for embedded loopback labs

An opt-in `OnvifServerGroup(httpPort, maxDevices, soapWorkers)` gives a group
one loopback HTTP listener, a bounded shared SOAP worker pool and a shared UDP
discovery selector. Start each camera with `group.start(config, identity,
eventConsumer)`; close the returned camera to remove just its endpoints, or
close the group to stop all cameras. Each camera keeps its own unicast UDP port,
UUID-prefixed SOAP paths, identity and protocol state. Group configuration uses
`httpPort=0` in each camera config because the group owns the HTTP port; no LAN
multicast or managed recording workers are allowed in this mode.

The group still requires one UDP socket per camera and sufficient file
descriptors. SOAP capacity and latency depend on the configured worker count and
request mix. The configuration ceiling is not a measured capacity guarantee.

See [the opt-in loopback load exercise](docs/shared-transport-scale.md) for
the protocol checks and reproduction steps.
