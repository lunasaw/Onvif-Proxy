# 国标 Lab 对照验收矩阵

基线：Voglander 的 LabClientController、ServerPanel 和 protocol-lab.ts；同一个动作有不同协议语义，不能按 SIP 指令名称机械映射。此文档标注当前验收范围而非 ONVIF 认证。未实现的能力标为**不支持**，保留按服务扩展的入口。

| 国标能力 | ONVIF 对应操作 | 验收门槛 |
| --- | --- | --- |
| 模拟设备可启动/停止、注册、认证、重连 | 独立虚拟摄像头启动/停止、WS-Discovery、服务地址直连、WS-Security | 独立进程正反例；回环和实际授权网段分开记录 |
| 心跳、在线状态、设备信息 | 主动探测、GetSystemDateAndTime、GetDeviceInformation、GetCapabilities | 断开与恢复可观测；一次发现缺失不等于离线 |
| 通道目录、预览、点播停止 | Media1 GetProfiles、GetStreamUri、按 Token 主/子码流、RTSP 客户端关流 | FFmpeg 解码画面；控制面请求数和媒体面分开统计 |
| 云台移动、停止、状态、预置位 | PTZ ContinuousMove / RelativeMove / AbsoluteMove / Stop / GetStatus、Get/Set/Goto/RemovePreset | Client 收到状态、Server 内部状态可查询，验证失败入参及停止后位置不漂移 |
| 告警上报、建立订阅、续订、退订 | PullPoint Create/PullMessages/Renew/Unsubscribe | 模拟器生成可追溯的事件，退订后不能再拉取；不把 SDK 成功回执当成事件 |
| 系统级事件订阅的 SDK 输入 | Events GetEventProperties 与 PullMessages 的无损读取 | [B1 原生输入](contracts/device-event/v1/README.md)覆盖两个移动主题、命名空间重定义、重复项、错误和释放。提供能力与线事实，设备登记、订阅持有和业务判断归平台 |
| 设备录像查询和回放 | Recording/Search/Replay 能力（支持它的设备才开启） | 只读外部存档支持 UTC 区间重叠检索、RTSP 回放解码和播放器 TEARDOWN；可选模拟器预置任务支持合成源录像启停；真机写入、UTC 精确跳转和完整 Profile G 不支持，可扩展 |
| 配置读取、修改、重启 | 依服务能力对应的 ONVIF 设备/媒体配置或 SystemReboot | 配置改完重新读回；没有等价支持的操作标为不适用 |
| SIP REGISTER、BYE、国标移动位置上报、国标语音广播 | 无一一对应；设备发现、RTSP 会话关闭与 ONVIF 标准控制分别处理 | 不提供同名占位接口；ONVIF Audio Backchannel 独立看设备声明，不宣称等同 |
| 布撤防、告警历史 | 与设备事件、规则/厂商能力有关，没有普遍通用的一对一操作 | 不以通用模拟 ACK 冒充设备已布防 |

## 本版状态

- **通过**：模拟设备启停、单播发现、鉴权正反例、信息和能力、主辅码流实际解码、PTZ 与预置位、PullPoint 全生命周期、外部配置存档目录与真实回放。
- **不支持，可扩展**：设备侧启停录像、时间段搜索、事件历史、通用布撤防、配置写入、重启、Audio Backchannel、Media2 与 HTTP Digest。后续按 Client 各服务和 Server 路由增加实现，不返回占位成功。
- **无直接映射**：SIP REGISTER/BYE、国标移动位置和广播。无需在 ONVIF 层伪造 SIP。
- **未验**：局域网组播、实体摄像头和厂商兼容。
