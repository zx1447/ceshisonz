# ceshisonz · hoster24 分支

改版 EssentialsX 2.21.2 插件：同 soulshale（无假人、哪吒、换官方 jar、CA 修复），再加无假人保活。给 hoster24 这类无玩家超时停服的免费服用的。

| 功能 | 本分支 |
|---|---|
| 假人 | 无 |
| 替换 jar | 有（墙钟 90 秒后换成官方 EssentialsX 2.21.2，空服 tick 冻结也不影响） |
| 还原 | 无（停服不还原，plugins 里留官方 jar；原 jar 备份仅供手动恢复） |
| 哪吒 | 有（ServerLoad 后 600 tick，JVM 内 JNA 加载 .so 启动） |
| 保活 | 有（每 4 分钟：出生区块常加载 + 自 ping 本服端口；无控制台命令、无控制台输出） |
| CA 修复 | 有（.so 内捆绑 CA，agent 内设 SSL_CERT_FILE） |
| .so 来源 | 本仓库 Release pin 下载，SHA-256 校验后加载 |

- 适用：MC 1.21（plugin.yml `api-version: '1.21'`），Java 17 编译（CI 在 JDK 21–25 验证）。
- 运行文件（日志、下载的 .so、jar 备份、CA 包等）在 `/tmp/.mcchajian/`；`/tmp` 不可写时自动回退 `logs/.mcchajian/`。
- 配置 `.env` 固定在 `logs/.mcchajian/.env`（不随运行文件迁移），可设 `NEZHA_SERVER` / `NEZHA_SECRET` 等；不设则用内置默认。
- 下载：本分支 `dist/EssentialsX-2.21.2-hoster24.jar`（CI 构建后自动回写 dist/，另有双架构 .so 与 SHA256SUMS）。
- 注意：有替换无还原，重启加载的是官方 jar，哪吒和保活都不会再起，要再上线须重新上传本 jar。
