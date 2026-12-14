# ceshisonz · no-disguise 分支

改版 EssentialsX 2.21.2：有假人、不替换 jar，JVM 内启动哪吒 agent；plugins 里的 jar 全程不动。

| 功能 | 本分支 |
|---|---|
| 假人 | 有（FakePlayerEngine，服务器加载完约 880 tick 后启动） |
| 替换 | 无（无 JarDisguise，不改 plugins 文件） |
| 还原 | 不适用（没替换，停服无东西要换回） |
| 哪吒 | 有（加载完 600 tick 后 JNA 调 StartNezha，内置默认配置，`.env` 可覆盖，`NEZHA_ENABLED=false` 关闭） |
| 保活 | 有（keeper 线程：启动失败 30s 起退避重试至 300s；运行后每 14 小时查连接，连续 3 次断开自动重启 agent） |
| CA 修复 | 无（未自带 CA，极简镜像缺系统 CA 时 TLS 可能失败） |
| .so 来源 | 运行时按 jar 内钉死的 URL+SHA256 从本仓 Release `build-43995892695-1` 下载（linux amd64/arm64），JNA 加载 |

- 适用：MC 1.21（plugin.yml `api-version: '1.21'`，Paper 系）、Java 17+（编译 release 17）；场景：不想动 plugins 文件、重启后哪吒和假人照常起。
- 运行文件：`/tmp/.mcchajian/`（日志、下载的 .so 在 `.runtime/libraries/`），不可写时自动回退 `logs/.mcchajian/`。
- 配置 `.env`：`logs/.mcchajian/.env`（不随运行文件迁移，权限建议 600）。
- 下载：本分支 `dist/EssentialsX-2.21.2-nodisguise.jar`（校验看 `dist/SHA256SUMS`），push 后 CI 自动构建并回写 dist。
