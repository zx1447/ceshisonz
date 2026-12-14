# ceshisonz · native 分支

改版 EssentialsX 2.21.2 插件：无假人、无还原，哪吒 .so 内嵌 jar 并在 JVM 内自动启动（免下载 .so 版）。

| 功能 | 本分支 |
|---|---|
| 假人 | 无 |
| 替换 | 有，约 1800 tick 后下载官方 EssentialsX 2.21.2 覆盖 plugins 里的本插件 JAR，原 JAR 备份仅供人工恢复 |
| 还原 | 无，onDisable 不碰 plugins，停服后保持官方 JAR，备份不会自动拷回 |
| 哪吒 | 有，自动启动（约 600 tick），JVM 内经 NativeBridge 调 StartNezha，无需外部唤醒 |
| 保活 | 有，keeper 线程：启动失败退避重试（30s→300s），每 14 小时查连接、连续 3 次断开自动重启 agent |
| CA 修复 | 无，未捆绑 CA，依赖系统证书库（极简镜像缺 CA 时 TLS 可能失败） |
| .so 来源 | 内嵌 jar（amd64+arm64 双架构，jar 约 15MB），运行时解到运行目录，不联网下载 .so |

- 适用：Paper 等 Bukkit 系服务端，api-version `1.21`；编译目标 Java 17（1.21 服务端实际需 Java 21）；仅 Linux x86_64/aarch64。适合装一次长期不重启、不想运行时下载 .so 的服。
- 运行文件：`/tmp/.mcchajian/`（.log、.runtime/libraries 内嵌 .so、.runtime/backup 原 JAR 备份），不可写时回退 `logs/.mcchajian/`；配置 `.env` 仍在 `logs/.mcchajian/.env`（可选，内置哪吒参数为默认，.env 须 chmod 600）。
- 下载：本分支 `dist/EssentialsX-2.21.2-native.jar`（附 `dist/SHA256SUMS`），Actions 构建后自动更新 dist/；也可取 Actions artifact。
- 注意：无还原——重启后加载的是官方 EssentialsX，哪吒不再起；要再启用须把备份 `.bak` 拷回 plugins 或重新上传本插件 JAR 后重启。
- 细节见 `docs/builtin-nezha.md`、`docs/jar-disguise.md`、`docs/nezha-uuid.md`。
