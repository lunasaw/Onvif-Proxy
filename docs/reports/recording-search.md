# ONVIF 设备录像：只读归档验收

独立 Java 17 SDK 和模拟器进程通过真实 HTTP/SOAP 通信。模拟器仅对显式配置的外部 RTSP 归档开放 Recording/Replay；仅当同时提供合法的 UTC 起止时间时才开放 Search。不会把直播或平台云录像当作设备录像。

参考 [ONVIF Search WSDL](https://www.onvif.org/ver10/search.wsdl) 与 [Recording Search 规范](https://www.onvif.org/specs/srv/rsrch/ONVIF-RecordingSearch-Service-Spec.pdf)。`FindRecordings` 不带时间范围参数；Java SDK 对设备返回的 `EarliestRecording`/`LatestRecording` 作半开区间 `[from, to)` 重叠判断。它们描述归档最早及最晚时间，不证明中间无缺口。播放器发起真实 RTSP 连接并负责 TEARDOWN，没有对应的 SOAP 播放停止命令。

| 场景 | 结论 |
|---|---|
| 归档内时间段和左右两端部分重叠 | 返回同一归档及 UTC 起止时间 |
| 两端仅相接、零长度时间段 | 仅相接返回空；零长度请求拒绝 |
| Search 会话回收 | 连续 34 次成功，未耗尽 32 个活动会话；客户端结束请求后释放 |
| 实际回放 | FFmpeg 解码 12 帧，逐帧 MD5 与归档 MP4 一致，未使用直播 |
| 播放结束 | RTSP 服务端接收客户端 TEARDOWN 并释放读取会话 |
| 回归 | 通过设备时间、PTZ 移动和停止、预置位、PullPoint 独立进程测试 |

实测介质是 FFmpeg 生成的 3 秒 H.264 测试卡 MP4，通过 MediaMTX v1.12.3 的仅 RTSP 测试构建提供；其 HLS 功能未启用或测试。

```json
{"searchWindows":"passed","sessionsReleased":true,"decodedFrames":12,"sourceFrameHashMatch":true}
```

```text
[RTSP] [session] is reading from path 'archive', with TCP, 1 track (H264)
[RTSP] [session] destroyed: torn down by client
```

## 复验

先 `mvn package`。准备可通过同主机 RTSP URI 访问且不混同直播的 MP4 归档，开启 RTSP 服务端访问日志。

```bash
python scripts/recording-search-smoke.py \
  --archive-rtsp rtsp://127.0.0.1:18954/archive \
  --from-utc 2026-01-01T00:00:00Z --to-utc 2026-01-01T00:00:03Z \
  --compare-mp4 /path/to/archive.mp4
```

独立 smoke 需本机 FFmpeg，默认检测返回流的前 12 帧；若 RTSP 提供方不能从文件头开始，则去掉帧比对选项或改用稳定测试卡。现有 `scripts/smoke.py` 的 ZLM 联调也将查询结果与实际加载的独立 MP4 RTSP URI 对比。

## 不支持 / 验收边界

- 本模拟器不负责写入录像、录制任务启停和保留策略；不支持事件/元数据检索、任意 XPath 或源过滤。
- 客户端提供归档索引和 RTSP URI，不会把归档切成请求长度；日期到 RTSP `Range: clock=` 定位、反向播放和媒体录像任务不在本次实现中。
- 不等同于摄像头 Profile G 认证；真实厂商摄像头、Voglander 页面、WebRTC 录像播放和平台云录像必须单独验收。

## 可选录像启停模拟

使用 `--record-directory` 启用模拟器内置的一次性录像任务。必须配置 WS-Security 用户名/密码和同主机的 `--replay-rtsp`，不能同时传静态 `--archive-start`/`--archive-end`。目录须为已存在、可写且不含 `onvif-device-archive.mp4` 的专用目录。模拟器从 FFmpeg 实时生成固定测试画面，不读取摄像头、网络流或第三方视频，不采用预录文件。任务运行上限 60 秒，完成后 `ffprobe` 解析实际视频时长后才原子发布 MP4。服务退出不视为有效停录。

- `GetRecordingJobs`：一个预置录像任务。
- `GetRecordingJobState`：验证实际录制开始或结束。
- `SetRecordingJobMode(Active / Idle)`：开始 / 停止并完成录像。
- 活动录制不进入归档索引；有完成的媒体后，Search 返回同一录像令牌，Replay URI 由外部 RTSP 服务映射到刚生成的文件。

准备本地 RTSP 服务（如仅启用 RTSP/TCP 的 MediaMTX），让 `/archive` 在有读取请求时执行：

```bash
ffmpeg -nostdin -re -stream_loop -1 -i /your/lab/onvif-device-archive.mp4 \
  -c:v copy -an -f rtsp -rtsp_transport tcp rtsp://127.0.0.1:18955/archive
```

随后：

```bash
python scripts/managed-recording-smoke.py \
  --record-directory /your/lab --archive-rtsp rtsp://127.0.0.1:18955/archive
```

**实测**：此前没有任何归档文件，模拟器完成后生成 3.583333 秒 H.264 文件；搜索窗口匹配；回放解码 12 帧与新文件内容逐帧相等；服务器收到 TEARDOWN 并释放读取会话。

```json
{"jobStarted":true,"jobFinalized":true,"searchWindows":"passed","decodedFrames":12,"sourceFrameHashMatch":true}
```

仅一个合成源、一个预置任务和一个归档，范围是模拟器功能，不等同于设备硬件认证。起点取模拟器启动录制请求的时间、时长来自实际视频轨；本次不承诺逐帧 UTC 对时、跨进程索引恢复、动态任务 CRUD、循环录像及保留或清理、真实设备和 Voglander 页面连通。
