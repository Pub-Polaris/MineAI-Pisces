# headless NeoForge 测试服

> 用**专用服**替代客户端：没有渲染、启动快、可连续跑，而且假玩家本来就在服务端。
> 用户 2026-11-29 定：`用这个 nf 服务端 jar 替代 nas 上的那个客户端`。

## 为什么

| | 客户端 + 单人世界 | 专用服 |
| --- | --- | --- |
| 启动到可操作 | ~60s（资源 + 世界 + 渲染） | ~10–20s |
| 图形/显存 | 要 | 不要 |
| 决策机开销 | 和玩家客户端同一个 JVM → 变成操作延迟 | 独立进程，互不影响 |
| 无人值守 | 要窗口 | 可以 |

## 安装

```bash
node tools/setup-testserver.mjs                          # 默认 .data/testserver（本地盘）
node tools/setup-testserver.mjs --dir P:\MC_DSH_SERVER   # 放到 NAS 共享盘
node tools/setup-testserver.mjs --force                  # 重装
```

脚本做的事（幂等）：

1. 从 **BMCLAPI 镜像**下载官方 installer（`maven.neoforged.net` 本机直连超时）：
   `https://bmclapi2.bangbang93.com/maven/net/neoforged/neoforge/21.1.267/neoforge-21.1.267-installer.jar`
2. 把 `F:\SAK\.minecraft\libraries` 里已有的依赖 seed 进 `libraries/`（installer 发现文件在就跳过下载）。
3. `java -jar installer.jar --installServer <dir> --mirror <BMCLAPI>`。
4. 写 `eula.txt` / `server.properties` / `user_jvm_args.txt`。
5. 把 `mc-mod/build.jar` 部署到 `mods/dshmc-bridge-<ver>.jar`（先清掉旧的同 modid jar）。

## 端口与目录

| 项 | 值 |
| --- | --- |
| 游戏端口 | `25666`（只绑 `127.0.0.1`） |
| RCON 端口 | `25675`（密码在 `<dir>/rcon.txt`，不进版本库） |
| 世界 | `<dir>/testworld`（超平坦，`level-type=minecraft\:flat`） |
| 日志 | `<dir>/logs/console.log` |
| JVM 参数 | `<dir>/user_jvm_args.txt`：`-Ddshmc.autoSpawn=true -Ddshmc.brain=true …` |

## 启停

```bash
node tools/testserver.mjs start            # 启动 + 等 RCON 就绪
node tools/testserver.mjs status           # running/stopped + 端口 + list
node tools/testserver.mjs console "list"   # 发服务器指令
node tools/testserver.mjs stop             # RCON stop，40s 不退再按 PID 杀
node tools/testserver.mjs reset            # 停服 + 删测试世界
```

**只按 PID 文件杀**，绝不再批量杀 `javaw`（`AGENTS.md` 里踩过两次，会连用户客户端/服务端一起干掉）。

## MCS（P:\MCS）已替换为 NeoForge（2026-11-29）

用户裁定：**「mcs 就是你要替换的服务端，直接替换它 jar 就行了，别的不动，你在这个服务器内测试」**。

| 项 | 状态 |
| --- | --- |
| 原版 jar | 备份为 `P:\MCS\server.jar.vanilla-backup`（51,627,615 B） |
| 现在的 `server.jar` | **NeoForge server starter**（`https://github.com/NeoForged/serverstarterjar/releases/latest/download/server.jar`，25,891 B） |
| 启动 | 原 `start.cmd`（`java -jar server.jar`）照常可用 —— starter 会按 `run.bat` + `user_jvm_args.txt` 重开 JVM；也可以用 `node tools/testserver.mjs start --dir P:\MCS` |
| 安装产物 | `run.bat` / `run.sh` / `user_jvm_args.txt` / `libraries/` / `libraries/net/neoforged/neoforge/21.1.267/neoforge-21.1.267-server.jar` |
| 世界 | 原 `P:\MCS\world` 不动，NeoForge 1.21.1 直接打开（同 MC 版本） |
| mod | `P:\MCS\mods\dshmc-bridge-0.44.0.jar` |
| JVM 参数 | `P:\MCS\user_jvm_args.txt` 末尾追加 `-Ddshmc.autoSpawn/fakeName/brain/dumpDecisions` + UTF-8 编码 |
| RCON | `server.properties`：`enable-rcon=true`、`rcon.port=25575`、密码在 `P:\MCS\rcon.txt` |
| 端口 | 游戏 `25565`（原样） |

安装时踩的坑：

1. installer 会从 `maven.neoforged.net` 拉库（本机不通）→ 先把 `.data/testserver/libraries`
   用 robocopy `/MT` 同步到 `P:\MCS\libraries`（1366 个文件），installer 发现文件在就跳过下载。
2. `--server-jar` 要的 starter 来自 GitHub，**Java 下载失败（PKIX：本机反代证书）** →
   用 `curl.exe` 下载后放到 `P:\MCS\server.jar`（见上表）。
3. 首次启动完成：`Done (0.818s)!`，RCON 就绪；`node tools/e2e.mjs --dir P:\MCS` → **4/4 PASS**
   （`pickup before=0 after=1`，`walk moved=6.2`，`astar-budget 7ms`，`nofreeze maxGap 65ms`）。

## 迁到 NAS

`P:` 是 **SMB 共享**（`\\NAS\Vol3`）。上面的 MCS 替换已经发生在 NAS 的共享目录里，
但 **java 进程跑在启动它的机器上**（现在这台 PC）。要真正在 NAS 上常驻，需要 NAS 侧
Java/容器 + SSH（交互式密码，`skill nas-facts`），这一项留给用户决定。

## 已知坑

- installer 的下载源必须走 `--mirror`，否则卡在 `maven.neoforged.net`。
- 专用服没有窗口，`tools/stop-client.mjs`（按窗口标题白名单）不会认它。
- 超平坦世界没有树；`pickup` 场景自己放方块，不依赖地形。
- `server.properties` 里 `max-tick-time=-1`，否则一次长 tick 会被 watchdog 判死。
---

## 和平难度（2026-11-29 起）

测试服固定跑 `difficulty=peaceful` + `spawn-monsters=false`：史莱姆等 mob 会把自检打断
（曾把 L2 的 13 个场景一起打红）。`tools/e2e.mjs` 启动测试服后还会再发一次
`difficulty peaceful` 与 `gamerule doMobSpawning false`，防止 properties 被重置。