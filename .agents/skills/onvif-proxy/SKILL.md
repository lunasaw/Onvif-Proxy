---
name: onvif-proxy
description: 用于 ONVIF 客户端、设备端、SOAP 动作、能力声明、Provider 接口及设备模拟器和平台的 SDK 交接。
---

# ONVIF 专业流程

结合[公共协作流程](../contract-collaboration/SKILL.md)，核对[能力对照表](../../../docs/parity-matrix.md)与[Provider 契约](../../../docs/provider-contracts.md)。从仓库根执行验证。

## 新环境依赖与基线

配合 `$voglander-workflow` 的公共预检，在本仓全新环境中按需补齐以下本仓专属依赖：

- **构建与校验**：JDK 17+（编译参数 `maven.compiler.release=17`）、Maven 3.9+、Bash（按需 Python 3 运行仓库内 smoke 脚本）；仅涉及配套 HTTP 接口或 JSON Mock 评审时按 `$voglander-workflow` 补齐 `apifox-cli@2.2.12` 与鉴权。
- **离线基线命令**：`bash scripts/mock-contracts.sh`（纯 JDK 17 内存验证客户端、服务端与 Provider，不监听端口、不连摄像机）及 `mvn -B test` / `mvn -B verify`。

## 先确定契约

1. 区分 `onvif-client` 发起和解析请求、`onvif-server` 暴露动作与设备状态、消费方实现 Provider 的职责。记录服务版本、命名空间、Action、端点、设备与 Profile 标识、请求和响应、SOAP Fault 及超时。说明可选字段、默认行为及旧构造器兼容性。
2. 以脱敏 XML、Provider 输入与预期状态固定案例。按影响核对能力声明与实际支持的动作。发现、媒体、云台、事件、录像和回放分别登记，不能用一个动作成功代替整个设备兼容。配套 HTTP 控制接口和 JSON Mock 先在 Apifox 评审。
3. 发生行为变化时分别通知平台客户端与模拟器设备端的责任人，交接 Maven 制品坐标和版本、能力差异、错误映射、迁移次序及回退版本。只在已有沟通授权的范围内对外发送。

## 独立开发和验收

- 使用 JDK 17 运行 `bash scripts/mock-contracts.sh`。在内存中验证候选客户端、服务端和 Provider，无需监听端口、启动平台或连接摄像机。检查脚本实际执行的用例，按影响补充正反例和读回断言。
- 核对未知标识、参数越界、不支持动作、取消、订阅超时、重复释放和多设备状态隔离。录像检索与回放要区分录像对象、时间范围、定位与实时预览。用独立状态验证控制结果，不能只验 SOAP 成功。
- 开发与独立 QA 在同一 SHA、同版输入上各自运行和计数。功能回放不做视觉验收。真实互通、媒体解码或负载另按明确授权取证，历史报告不计入本轮。

交付前核对 [Java CI](../../../.github/workflows/java.yml) 与[发布过滤器](../../../.github/workflows/release.yml)。制品发布和消费方升级分别确认。
