# HANDOFF —— 给接手的人

> 更新：2026-12-03　｜　mod **0.44.0**　｜　文档索引：`docs/README.md`
> 最新状态先看下面的「2026-12-02 当前状态」，后面的 11-29 段落是历史快照。
> 上一版 HANDOFF 是"客户端 + 假玩家刚落地"的阶段，以本文为准。

---

## 一句话现状

**她跑在服务端进程里**，能自己选目标、走、爬、挖、种田、盖房、围院子、整理、骑猪/船、
夜里自保、溺水自救、接话/多轮对话，且**混合策略（仅 survive 用模型）已上线**。
验证是 **`node tools/e2e.mjs`**（**73 个场景，默认 67**），分三层：
L0 离线门禁（改完必跑）/ L1 安全集（`--quick`，不改世界）/ L2 全量（会改世界，只在 `.data/testserver`）。
**日常玩不要跑全量**；真服 e2e 必须 `--yes`，全量前自动快照，回滚用 `node tools/world-restore.mjs`。

---

## 2026-12-03 当前状态（最新）

- 运行时全嵌入 Java mod：`body/`（Body Contract）、`mlp/`（Java 推理）、`swarm/`（服务端 100 bot）、`input/InputRecorder`。
- MLP：PyTorch XPU（Arc B580）离线训练器；raw-input 混合头 82→64→20；C# CPU 训练器保留对照。
- 100 bot：testserver 100 个假玩家，20s 决策 2332 次、0 失败、0 死亡；`nofreeze` maxGap=64ms。
- 游戏内：`/dshmc menu` 31 个可点击项；F9 客户端 GUI 扩展。
- 验证：`test-brain` 全绿（含 NightSafety/BodyContract/MlpPolicy/RawInputPolicy/SwarmMetrics）；L1 8/8；L2 **67/67**（含 night-shelter/phantom-guard）。
- **MCS 已部署新 jar**（23:38；NightSafety/Java Body/100 bot/GUI）；审计 #3 跑到约 01:38。JS `mc-bot/` 冻结 LEGACY。

---

## 2026-12-02 当前状态（历史）

### 里程碑

| 里程碑 | 状态 | 证据 |
| --- | --- | --- |
| M0 地基 | ✅ | 50 个自检场景；三层测试；快照回滚 |
| M0.5 基础层 | ✅ | Schedule / Exploration / FallProbe / WallProbe；trace-train / eval-run fixture |
| M1 生存自足 | ⏳ 稳定性 ✅ / 生存已大修，待审计 #2 | 无崩溃/无卡死；溺水自救、死亡循环修复（4s 无敌 + 撤离）、攻击阈值 hp>16、home anchor；修复后 20 分钟 0 次死亡 |
| M2 日常与目标 | ✅ | 探索/建造（house+yard）/整理/tidy；骑猪 + 骑船；24h 动机；自主决策 100% |
| M3 关系与对话 | ✅ | talk-reply / talk-memory / talk-persist；talk-stats 统计 |
| M4 学习闭环 | ✅（仅 survive 混合） | 规则+survive 用模型：acc 97.9% / macroF1 73.4% > 规则 60.9%；PolicyRuntime 已上线，线上 basis rule 96%/policy 4% |
| M5 像人评估 | ⏳ 只差真人盲评 | eval-run 报告（31 题，像人率 51.6%/可行率 93.5%/0 档 2）；blind-sheet.md 31 题工作表已生成 |

### 部署/运行状态

- 正式服 P:\MCS 运行 mod 0.44.0（含混合策略 + 死亡循环修复）。**待部署**：home anchor、ride-boat 批次。
- 策略文件：P:\MCS\dshmc\policy.json（trace-train 导出；/dshmc policy [status|reload|on|off]）。
- 长跑审计：.data/longrun/audit-*.json/.txt；报告 docs/DSH/长跑审计_261201.md（#2 待出）。
- 聊天：P:\MCS\dshmc\say_memory.json；统计 node tools/talk-stats.mjs --dir P:\MCS。

### 先读哪些文档

1. AGENTS.md 的「坑」——几乎所有踩过的坑都在那里；
2. docs/DSH/生存修复_261201.md / 策略上线_261201.md（最近两轮的核心改动）；
3. docs/ROADMAP.md / docs/NEXT_STEPS.md（下一步）。

### 已知未做/待用户

- **M5 真人盲评**：需要人按 docs/eval/blind-sheet.md 填 0/1/2 → eval-sheet --score。
- shelter 屋顶/放墙已修，但"家 = 出生点"仍可能被怪围；/dshmc home set 需人工或建屋后固定。
- 长时间（>24h）动机与库存积累还没验证。

---

## 世界重置与测试分层（2026-11-29）

- **MCS 世界已重置**（用户 18:54 删档）：旧 `motives.json` / `memory.json` 已归档为
  `P:\MCS\dshmc\*.old-20261129-185410`，新世界从出生点 `-2,70,-3` 开始，她 20 血在线。
  旧的锚点/记忆坐标不属于新世界，**不要恢复**。
- **测试三层**（详见 `docs/TESTING.md`）：
  | 层 | 命令 | 改世界 | 重启 |
  | --- | --- | --- | --- |
  | L0 | `test-brain` / `test-astar` / `run-all` / `check-linkage` | 否 | 否 |
  | L1 | `e2e --quick`（testserver）或 `--quick --no-restart --yes --dir P:\MCS` | 否 | 可选 |
  | L2 | `e2e`（19 场景，只 testserver；真服要 `--allow-world-changes --yes`） | 是 | 是 |
- 真服任何 e2e 都要 `--yes`；先看计划：`e2e --dry-run --quick --dir P:\MCS --yes`。
- 世界快照：`node tools/world-restore.mjs --list` / `--restore <名> --dir P:\MCS --yes`。
- 四根柱子与颗粒度约定见 `docs/ALIGNMENT.md`；"碎碎念"原始笔记在 `.data/notes/`（本地，不进仓库）。

## 这个项目是什么

让 DSH 里有一个**像真人的 Minecraft 玩家**。用户的三条硬要求：

1. **别假** —— 宁可慢，不要演。
2. **她自己玩** —— 不依赖 DSH 在线，不依赖用户开客户端，不抢用户的鼠标键盘。
3. **判断以世界真相为准** —— 位置、背包、`blockAt`；命令返回 `ok` 不算数。

方向与判据见 `DIRECTION.md`；文档（架构/测试/契约/每轮排查）见 `docs/`。

---

## 架构（现在）

```
专用服 / 单人世界（服务端进程内）
├── server/FakePlayer          假玩家（继承 ServerPlayer，无客户端连接）
├── server/ServerActions       走 / 爬 / 挖 / 放 / 用 / 打 + 最后两格精走（approach）
├── server/SelfTest            自检场景（pickup / walk / astar-budget / nofreeze）
├── brain/BrainRunner          挂在 ServerTickEvent.Post，每 500ms 决策一次
│   ├── Snapshot / Reflex / Goals / Decide / Plan   L0–L2
│   └── Pickup                 捡掉落物的独立状态机（决策层与自检共用）
└── bridge/*                   服务端 HTTP 桥、服务端权威合成、聊天钩子、配置

客户端（只有我们自己开 bot 客户端时装；PCL 正常启动的客户端里 mod 全程休眠）
└── TickHook / CommandExecutor 旧的"驱动本地玩家"半边，默认关闭（--client-bot 才开）
```

**关键设计**：`Config.ACTIVE = CLIENT_BOT || autoSpawn`。两个参数都没有 → **整个 mod 休眠**。

---

## 怎么跑（headless，推荐）

```bash
# 1) 一次性安装专用测试服（幂等；默认 .data/testserver）
node tools/setup-testserver.mjs

# 2) 启停
node tools/testserver.mjs start|stop|status|reset
node tools/testserver.mjs console "list"

# 3) 一条命令验证（构建 → 部署 → 重启 → 自检 → PASS/FAIL）
node tools/e2e.mjs
node tools/e2e.mjs --scenario pickup --keep
node tools/e2e.mjs --dir P:\MCS          # 在正式服 MCS 里验证（RCON 已开）

# 4) 人工看一次（不需要时别开，客户端重启 ~60s）
node tools/deploy-mod.mjs
node tools/launch-client.mjs --username Sakura --world 新的世界 \
     --bat "F:\SAK\1.21.1-NeoForge_21.1.267.bat" --brain
node tools/stop-client.mjs --wait 15000
```

离线门禁（改完先跑）：

```bash
node tests/run-all.mjs        # 插件侧 6 套
node tools/test-brain.mjs     # Java brain
node tools/test-astar.mjs     # A*（含预算回归）
node tools/check-linkage.mjs  # 联动 8 项
```

热重载：只能改**方法体**；加字段/改签名必须重启。`build-mod` 现在会打印
「结构变更 → 必须重启」或「只有方法体变化 → 可热重载」。

---

## 已验证（有日志/世界证据）

| 能力 | 证据 |
| --- | --- |
| 专用服里假玩家存在、决策机自转 | 测试服日志 `假玩家已生成` + `决策 act rule=` |
| 无客户端窗口 | 不需要 javaw，headless |
| 自己走 + 爬坡 | 测试服 `[SELFTEST] walk PASS moved=6.2` |
| **挖到的掉落物进背包** | `[PICKUP] 拾起 oak_log，背包 3 → 4`、`[SELFTEST] pickup PASS` |
| A* 不会拖死服务端 | `[SELFTEST] astar-budget PASS ms=9`、`nofreeze PASS maxGapMs=63` |
| 挖方块 / 合成 | 见 `HANDOFF` 旧版本与 `docs/DSH/` |
| **动机层**（anchor/code/obsession 不改求和、只做约束） | `[SELFTEST] motives PASS anchor=1 code=1 obs=1 persist=1 basis=motive` |
| **策略语料落盘**（JSONL：decision/result/event/beat） | `[SELFTEST] trace PASS rows=11 decisions=3`；MCS `dshmc/trace/world/*.jsonl` 持续增长 |

---

## 现在卡在哪 / 下一轮

1. ~~假玩家吃不到原版 `aiStep` 拾取~~ → **已解决**：`FakePlayer.tick()` 补 `doTick()`
   （真实玩家由连接 tick 驱动），`aiStep` 从 0 变为每 tick +1，原版拾取/饥饿/回血/药水恢复。
   见 `docs/DSH/假玩家tick链_261129.md`。
2. **SMELT 没接**（要开熔炉界面，独立一大块）。
3. 能力路线：武器盔甲 / 捡尸 / 夜间封洞 / 记忆 / 建造 / 战斗。
4. 决策层想法（未做，按性价比排）：
   - 目标承诺（`minCommitMs`，减少 idle↔main goal 抖动）
   - 失败率乘进效用（现在只有硬阈值屏蔽）
   - L2 真正上场（"到目标 X 的下一步"）
   - 离线学权重（日志里已有决策/结果对）
   - LLM 按需叫醒（只在目标层没把握时）

---

## 踩过的坑（同类错误别再犯）

### 方法论

- **不要靠"没有错误日志"推断正常**。两次重大 bug（树顶目标、悬空）都是加了
  「必然打印」的日志才定位。拾取这次也是靠**每秒一条**状态日志才看到"停在 2.0 格"。
- **先怀疑自己的测试夹具**，再怀疑实现（已发生 3 次）。
- **判据用世界真相**（背包/位置/tick 间隔），不用返回值。
- **服务端 tick 上不要放没有预算的同步工作**：单人世界里它=玩家的操作延迟。

### 具体坑

| 坑 | 现象 | 正解 |
| --- | --- | --- |
| A* 无时间上限 | `Can't keep up! Running 2064ms or 41 ticks behind`，玩家按键延迟 1–2 秒 | 12ms 硬预算 + 节点按距离缩放；见 `docs/DSH/输入延迟_261129.md` |
| A* 目标到不了时最贵 | 闲逛每 500ms 重选目标、每次跑满节点 | 闲逛粘性 + 失败 3s 退避 |
| A* 可站判定 vs 执行层不一致 | 路能规划但走不动（树叶可规划不可走） | 只走路不挖的执行层用**纯空气路径** `findAirPath` |
| 拾取判据 2 格 | 停在 2.0 格空等 8 秒 | 原版拾取盒 ≈1.42 格；用 1.1 + 精走最后两格 |
| 「走不过去」也 return true | 目标永不失败、每 500ms 重规划 | 如实返回 `walkTo` 结果 |
| 热更加字段 | `NoSuchMethodError` | `build-mod` 结构提示；加字段/改签名必须重启 |
| `maven.neoforged.net` 不通 | installer 卡住 | `--mirror https://bmclapi2.bangbang93.com/maven`（详见 `docs/TESTSERVER.md`） |
| PowerShell 写源码带 BOM | `javac: 非法字符 '\ufeff'` | 用 `edit`/`write` 工具，别用 `Set-Content -Encoding utf8` |
| 重复 jar | 按键卡住、要按住 1–2 秒 | `tools/deploy-mod.mjs` 强制唯一（客户端与测试服都要） |

---

## 环境事实

| 项 | 值 |
| --- | --- |
| 客户端 | `F:\SAK\.minecraft\versions\1.21.1-NeoForge_21.1.267` |
| 客户端 mods | 同上 `\mods`，**只能有一个** `dshmc-bridge-*.jar` |
| 测试服（scratch） | `.data/testserver`（gitignored）；游戏 25666 / RCON 25675，只绑 127.0.0.1 |
| **MCS（正式服）** | `P:\MCS`（`\\NAS\Vol3`）。**已替换成 NeoForge 1.21.1 + 本 mod**：原版 jar 备份为 `server.jar.vanilla-backup`，现在的 `server.jar` 是 NeoForge starter，`start.cmd` 照常可用；RCON 25575（密码 `P:\MCS\rcon.txt`） |
| MCS 测试 | `node tools/e2e.mjs --dir P:\MCS`（8/8 PASS；`--keep` 跑完不停服） |
| NAS | `P:` = `\\NAS\Vol3`；java 跑在启动它的机器上 |
| JDK | `F:\Program Files\Java\jdk-21.0.12` |
| 编译用客户端 jar | `...\libraries\net\minecraft\client\1.21.1\client-1.21.1-official.jar` |
| 日志 | 测试服 `.data/testserver/logs/console.log`；mod `%TEMP%\dshmc-bridge.log`；客户端 `%TEMP%\dshmc-client.log` |
| 配置 | `<gameDir>\config\dshmc.json` |
| DSH 插件 | `include:mc-player`（**已停用**；当前架构她跑在服务端 mod 里，不需要 DSH 在线） |

## `/dshmc` 指令

```
spawn [名字] | despawn | who
goto <x y z> | mine <方块> | attack | stop
selftest pickup,walk,astar-budget,nofreeze,motives,trace,smelt,chest,place,store,memory,lowhp-eat,bridge,run,freelook,use,sleep,door-walk,companion,together,house,farm,talk,pit-escape,farm-loop,mine,ride,talk-reply,shelter,wall-probe,fall-guard,daily-plan,bridge-ahead,stair-mine,explore-unknown,mine-down,tidy,talk-memory,talk-persist,motive-24h,yard,drown-escape,home-stock,policy-hybrid,home-anchor,ride-boat,home-light,craft-sword,stats,auto-build,phantom-shelter,respawn-safe,wander-unstick,death-recover,torch-around
motive list | motive home | motive clear
motive observe <title> <goal> <metric> <target>
motive code <forbid|require> <goal> [condition]
say <text> | follow [name] | come | place <block>
craft <item> [n] | eat | chest list|take|put <item> [n]
furnace status|put|take|smelt [item] [n] | status | trace on|off|status
```

## 关键 system property

| 参数 | 作用 |
| --- | --- |
| `-Ddshmc.clientBot=true` | 客户端半边工作（观察/上报/驱动本地玩家）；默认关 |
| `-Ddshmc.autoSpawn=true` | 进世界自动生成假玩家（专用服必须） |
| `-Ddshmc.brain=true` | 开决策机 |
| `-Ddshmc.dumpDecisions=true` | 每次决策打一行日志 |
| `-Ddshmc.fakeName=<名>` | 假玩家名字（**不能**等于账号名） |
| `-Ddshmc.skinFrom=<账号>` | 皮肤从哪个账号借 |
| `-Ddshmc.selftest=pickup,walk` | 服务端起来 3 秒后自动跑自检 |
| `-Ddshmc.keepRunning=true` | 单人世界失焦不暂停（仅客户端） |

---

## 下一步

见 `docs/ROADMAP.md`（M0→M5 里程碑）与 `docs/NEXT_STEPS.md`（P1 爬坑、P2 农场循环、P3 下矿、P4 说话进阶、P5 学习闭环、P6 观测）。

## mc-bot（M6 全能形态，2026-12-02）

- 新增 `mc-bot/`：M6.0 Body Contract v0 + M6.2a Mineflayer 无头客户端原型。
- 本地验收：`.data/vanilla-server`（1.21.1，25665）上 `node mc-bot/test/local-connect.test.mjs` **7 项 PASS**（登录/聊天回话/跟随/挖/放/重连）。
- M6.1 S 模式 MVP 已完成：`tools/selfhost.mjs`（复制本地存档→起 vanilla 服→Mineflayer 加入→备份→停止），见 `docs/DSH/S模式_261202.md`。
- 下一步：M6.1 完整版、M6.4b 完整决策/记忆迁移、M6.2b 公共服。
