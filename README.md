# ceshisonz · main 分支

改版 EssentialsX 2.21.2 插件：假人 + JAR 替换/还原循环 + JVM 内自动启动哪吒 agent（全功能版）。

| 功能 | 本分支 |
|---|---|
| 假人 | 有，FakePlayerEngine，服务器加载后约 880 tick 启动 |
| 替换 | 有，约 1800 tick 后下载官方 EssentialsX 2.21.2 覆盖 plugins 里的本插件 JAR |
| 还原 | 有，onDisable 先把备份拷回 plugins，下次启动仍加载本插件、循环往复 |
| 哪吒 | 有，自动启动（约 600 tick），JVM 内 JNA 调 StartNezha，无需外部唤醒 |
| 保活 | 有，keeper 线程：启动失败退避重试（30s→300s），每 14 小时查连接、连续 3 次断开自动重启 agent |
| CA 修复 | 无，未捆绑 CA，依赖系统证书库（极简镜像缺 CA 时 TLS 可能失败） |
| .so 来源 | 不内嵌；运行时从本仓库 Release 下载 libsys_linux_amd64/arm64.so，SHA-256 校验后缓存复用 |

- 适用：Paper 等 Bukkit 系服务端，api-version `1.21`；编译目标 Java 17（1.21 服务端实际需 Java 21）；仅 Linux x86_64/aarch64。适合需要假人保活、且会正常停服/重启的服。
- 运行文件：`logs/.mcchajian/`（.runtime/libraries 缓存 .so、.runtime/backup 存原 JAR 备份）；配置 `.env` 在 `logs/.mcchajian/.env`（可选，内置哪吒参数为默认，.env 须 chmod 600）。
- 下载：本分支无 dist/；推送触发 Actions 构建并发布 Release，取 Release 里的 `EssentialsX-2.21.2.jar`（.so 由插件自动下载）；也可取 Actions artifact `ceshisonz-plugin`（保留 14 天）。
- 注意：kill -9/断电时 onDisable 不跑，plugins 里会留官方 JAR，下次启动加载官方版、循环中断，须重传本插件；升级前先删 `logs/.mcchajian/.runtime/backup/*.bak`，否则停服还原会把旧版拷回。
- 细节见 `docs/builtin-nezha.md`、`docs/jar-disguise.md`、`docs/nezha-uuid.md`。
