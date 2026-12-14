# ceshisonz · singbox-tunnel 分支

以 no-fake-norestore 为原型：无假人、运行中把 plugins 里的 jar 换成官方版、停服不还原，JVM 内启动哪吒 agent，并自动部署 sing-box 代理节点（VLESS-WS + Cloudflare 临时隧道）。

| 功能 | 本分支 |
|---|---|
| 假人 | 无（无 FakePlayerEngine） |
| 替换 | 有（JarDisguise：约 1800 tick 后备份原 jar，再下载官方 EssentialsX 2.21.2 覆盖 plugins 里的 jar） |
| 还原 | 无（onDisable 不还原、无 restore()，备份只留手动恢复） |
| 哪吒 | 有（加载完 600 tick 后 JNA 调 StartNezha，内置默认配置，`.env` 可覆盖，`NEZHA_ENABLED=false` 关闭） |
| 代理节点 | 有（SingboxTunnel：onServerLoad 后墙钟线程自动部署，sing-box VLESS-WS 入站监听 127.0.0.1 随机端口，CF 临时隧道对外，节点链接写运行目录 `node.txt`；`SINGBOX_ENABLED=false` 关闭，`SINGBOX_UUID`/`SINGBOX_PORT` 可覆盖） |
| 节点凭据 | UUID 按公网 IP 派生（种子 `singbox-node-uuid:`），WS 路径由 UUID 派生，重启不变；只有临时隧道域名每次变 |
| .so 来源 | 哪吒 .so 按 jar 内钉死 URL+SHA256 从本仓 Release 下载；sing-box/bot .so 从 zx1447/nxso（xs/cfso 分支）下载并按代码内钉死 SHA256 校验，JNA 加载 |

- 适用：MC 1.21（plugin.yml `api-version: '1.21'`，Paper 系）、Java 17+（编译 release 17）、Linux amd64/arm64；场景：只要哪吒+代理节点不要假人，且停服后 plugins 里只剩官方 jar。
- 运行文件：`/tmp/.mcchajian/`（日志、.so、原 jar 备份、节点链接 `node.txt`），不可写时自动回退 `logs/.mcchajian/`。节点链接只写文件，不打控制台。
- 配置 `.env`：`logs/.mcchajian/.env`（不随运行文件迁移，权限建议 600）。
- 下载：本分支 `dist/EssentialsX-2.21.2-singbox-tunnel.jar`（校验看 `dist/SHA256SUMS`），push 后 CI 自动构建并回写 dist。
- 注意：重启后加载的是官方 jar，哪吒和节点都不再起，要恢复须重新上传本分支 jar。首次部署要下载 sing-box+bot 两个 .so（amd64 合计约 80MB）。
