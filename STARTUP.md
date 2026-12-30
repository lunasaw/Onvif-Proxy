# ONVIF 独立启动与检查

在 `onvif-proxy` 的 `dev` 分支根目录执行。需要 JDK 17 和 Maven 3.9+。本仓库的 `onvif-server` 能作为独立测试设备启动，`onvif-client` 可作为命令行客户端运行。仅运行 [Voglander](https://github.com/lunasaw/voglander/blob/dev/STARTUP.md) 或[设备模拟器](https://github.com/lunasaw/device-simulator/blob/dev/STARTUP.md) 时，二者通过 Maven 加载所需模块，无需额外启动测试设备。

## 1. 编译 dev 分支

```bash
java -version
mvn -version
mvn -B -DskipTests package
test -f onvif-server/target/onvif-server-0.1.0-SNAPSHOT.jar
test -f onvif-client/target/onvif-client-0.1.0-SNAPSHOT.jar
```

此处文件名对应本分支的 [pom.xml](pom.xml)。切换到发布标签后，请按该版本的实际文件名运行。

## 2. 终端一启动测试设备

```bash
java -jar onvif-server/target/onvif-server-0.1.0-SNAPSHOT.jar \
  --bind 127.0.0.1 --http-port 18081 --discovery-port 37020 \
  --main-rtsp rtsp://127.0.0.1:8554/live/main \
  --sub-rtsp rtsp://127.0.0.1:8554/live/sub
```

启动日志应给出 SOAP 入口和 UDP 发现端口。本例只在回环地址提供服务。默认主、辅码流由上面的参数指定，服务返回 URI，不会在 `8554` 发布视频。需要播放时换成可读取的实际媒体流。端口传 `0` 时由系统分配，客户端需随之调整。Ctrl+C 停止。

## 3. 终端二检查发现、设备和码流地址

```bash
CLIENT=onvif-client/target/onvif-client-0.1.0-SNAPSHOT.jar
java -jar "$CLIENT" discover 127.0.0.1 37020
java -jar "$CLIENT" inspect http://127.0.0.1:18081/onvif/device_service main
java -jar "$CLIENT" uri http://127.0.0.1:18081/onvif/media_service sub
```

分别检查发现结果中的设备地址、设备信息和辅码流 URI。此例未开启鉴权，只用于本机测试。需要测试鉴权时见 [README](README.md#单独运行-server)。

## 作为 SDK 使用

开发本分支可执行 `mvn -B -DskipTests -Dgpg.skip=true install`。当前 `dev` 的版本为 `0.1.0-SNAPSHOT`，Voglander 正式客户端锁定 `0.1.5`，设备模拟器锁定 `0.1.4`。本地安装快照不会替换这两套依赖。只运行平台或模拟器时保留各自 POM 中的版本。
