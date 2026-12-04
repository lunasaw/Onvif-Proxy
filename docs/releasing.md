# Maven 发布

PR 运行 Java 17 CI。与制品相关的改动合入 `master` 后，发布流程以对应提交构建，先验收独立 Client／Server 并生成 JAR、源码和 Javadoc。首次版本从 `0.1.0` 起，后续按发布工作流的运行编号递增 patch；重跑用相同版本，预演也会消耗编号，不承诺编号连续。不会提交版本变更回 `master` 或覆盖已发布的制品。

- **GitHub Packages**：依赖仓库 `https://maven.pkg.github.com/lunasaw/onvif-proxy`。仓库需要允许 GitHub Actions 写入 Packages；工作流使用仓库自带的令牌，无需 PAT 写回代码。发布成功后，同一提交建立 GitHub Release，并附 JAR、源码、Javadoc 和 SHA256 校验清单。
- **Maven Central**：需 Central Portal 授权 `io.github.lunasaw` 命名空间。请在仓库设置中配置现有命名的 Secrets：`OSSRH_USERNAME`、`OSSRH_TOKEN`（Central Portal 用户令牌）、`GPG_PRIVATE_KEY`、`GPG_PASSPHRASE`。仓库使用 Apache-2.0，`LICENSE` 和父 POM 的许可证一致。默认同时发布到 Central，设 `CENTRAL_PUBLISH_ENABLED=false` 可关闭新版本的自动 Central 发布。Central 签名和 GitHub Packages 发布互不阻塞。
- **手动重试**：在 Actions 的 **Publish ONVIF Maven packages** 选择 `master`。默认 `prepare` 只构建和测试；如 Central 尚未发布，可在同一提交重跑失败 job，或者只选 `central`，显式填入原版本。在重试上传前先确认目标仓库未收到该版本。首次 `0.1.0` 补发提交使用 `[central-backfill-0.1.0]`：先校验 Client/Server 与 `v0.1.0` 相同，只运行 Central，不再上传 GitHub Packages 或创建 Release。

Maven 坐标包括 `io.github.lunasaw:onvif-proxy`（父 POM）、`io.github.lunasaw:onvif-client`、`io.github.lunasaw:onvif-server`。
