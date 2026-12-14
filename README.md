# ceshisonz · 26.2-fake-nodisguise 分支

改版 EssentialsX 2.21.2 插件：带假人、JVM 内启动哪吒 agent，不替换 jar。给 Paper 26.2 用。

| 功能 | 本分支 |
|---|---|
| 假人 | 有（FakePlayerEngine，启动约 880 tick 后拉起） |
| 替换 jar | 无（plugins 目录永不修改） |
| 还原 | 不适用（没替换过，停服无须还原） |
| 哪吒 | 有（ServerLoad 后 600 tick，JVM 内 JNA 加载 .so 启动） |
| 保活 | 无（靠假人在线） |
| CA 修复 | 无（不带捆绑 CA，靠系统证书） |
| .so 来源 | 本仓库 Release pin 下载，SHA-256 校验后加载 |

- 适用：MC / Paper 26.2（plugin.yml `api-version: '26.2'`，paper-api 26.2.build.135-stable），Java 25。只跑 26.x，跑不了 1.21。
- 运行文件（日志、下载的 .so 等）在 `/tmp/.mcchajian/`；`/tmp` 不可写时自动回退 `logs/.mcchajian/`。
- 配置 `.env` 固定在 `logs/.mcchajian/.env`（不随运行文件迁移），可设 `NEZHA_SERVER` / `NEZHA_SECRET` 等；不设则用内置默认。
- 下载：本分支 `dist/EssentialsX-2.21.2-26.2-fake-nodisguise.jar`（CI 构建后自动回写 dist/，另有双架构 .so 与 SHA256SUMS）。
- 重启后仍是本 jar，哪吒照常自动起，无须重传。
