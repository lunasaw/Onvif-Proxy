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
