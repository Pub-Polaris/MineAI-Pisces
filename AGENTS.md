# AGENTS.md — MC_DSH 工作区

只写本工作区的机器事实与已踩过的坑。全局规则见 `~/.dsh/AGENTS.md`。
**长期主张与概念**见 `docs/THESIS.md`；**怎么干活**见下方"当前架构"与 `docs/`。

> 2026-11-29 重写：删掉了"客户端桥 + Baritone + DSH 插件驱动"时代的全部内容（已作废）。
> 旧代码仍在仓库（`mc-player/`、`brain2/`、`CommandExecutor` 等），**标 LEGACY，勿参考**。

## 目标

让 DSH 里有一个**像真人的 MC 玩家**：跑在自己的专用服里，本地决策机自转，不依赖 DSH 在线、
不抢用户键盘。判据见 `DIRECTION.md`；概念与路线见 `docs/THESIS.md`。

## 当前架构（一句话）

**服务端假玩家 + L0/L1 决策机**，跑在 `P:\MCS`（已替换成 NeoForge 1.21.1 + 本 mod）。
客户端只用于人工旁观（可选，默认不启用客户端半边）。

```
server/FakePlayer     假玩家（ServerPlayer 子类，自己驱动 tick）
server/ServerActions  走/爬/挖/放/用/打 + 最后两格精走 + 保命动作
server/SelfTest       /dshmc selftest 场景（73 个）
brain/BrainRunner     每 500ms 决策；AI 死亡复活；无资源时探索；夜间掩体/分段返航
brain/{Reflex,Goals,Decide,Plan,Pickup}
brain/{Motive,MotiveStore}  动机层：anchor/code/obsession（不进效用求和，见 docs/THESIS.md §11）
body/{BodyContract,BodyAdapter,ServerFakeBody}  纯 Java Body Contract（Mineflayer 不嵌入）
mlp/{MlpPolicy,RawInputPolicy}  原始输入→底层控制的 Java 推理
swarm/{SwarmRuntime,SwarmAgentBody,SwarmPlayer}  服务端 100 bot（只观察指标）
input/InputRecorder   客户端原始输入采集（-Ddshmc.recordInput=true）
bridge/{ServerEvents,ServerCraft,Trace}  服务端桥/合成/策略语料（docs/TRACE.md）
```

## 环境事实

| 项 | 值 |
| --- | --- |
| 正式服 MCS | `P:\MCS`（NAS 共享 `\\NAS\Vol3`）。NeoForge 21.1.267 + 本 mod；原版 jar 备份 `server.jar.vanilla-backup`；`server.jar` 现为 NeoForge starter；`start.cmd` 照常可用；RCON 25575（密码 `P:\MCS\rcon.txt`） |
| 测试服 | `.data/testserver`（gitignored）；游戏 25666 / RCON 25675，只绑 127.0.0.1 |
| 客户端 | `F:\SAK\.minecraft\versions\1.21.1-NeoForge_21.1.267`（版本隔离）；mods 只能有一份 `dshmc-bridge-*.jar` |
| 编译用客户端 jar | `...\libraries\net\minecraft\client\1.21.1\client-1.21.1-official.jar`（Mojang 映射，必需） |
| JDK | `F:\Program Files\Java\jdk-21.0.12` |
| 日志 | 测试服/MCS `.data/testserver/logs/console.log`、`P:\MCS\logs\console.log`；mod `%TEMP%\dshmc-bridge.log`；客户端 `%TEMP%\dshmc-client.log` |

## 工具

| 命令 | 作用 |
| --- | --- |
| `node tools/build-mod.mjs mc-mod` | 纯 javac 编译（零联网）；会提示"可热更 / 必须重启" |
| `node tools/deploy-mod.mjs [--target P:\MCS]` | 部署（清旧版、断言唯一） |
| `node tools/setup-testserver.mjs [--dir ...]` | 装 headless NeoForge 测试服（幂等） |
| `node tools/testserver.mjs start\|stop\|status\|console\|reset [--dir ...]` | 启停/RCON（PID 文件，绝不批量杀 javaw） |
| `node tools/e2e.mjs --quick` | L1 安全回归（8 场景，不改世界；默认 testserver） |
| `node tools/e2e.mjs` | L2 全量（73 场景，会改世界；testserver）；**默认跳过 smelt/mine/farm 系 6 个慢场景，跑 67 个约 190s**；`--slow` 才含全部 73 个 |
| `node tools/e2e.mjs --fast --scenario x` | 服务器已在跑时直接复用（不构建/不部署/不重启），单场景约 2s |
| `node tools/e2e.mjs --quick --no-restart --yes --dir P:\MCS` | 对运行中的真服发安全集（不重启） |
| `node tools/world-restore.mjs --list / --restore ...` | 世界快照列表/回滚（L2 前自动快照） |
| `node tools/decompile-mc.mjs [--classes a,b]` | 反编译本地 1.21.1 jar 到 `.data/mc-src/1.21.1`（Vineflower；核对原版行为用） |
| `node tools/test-mcp.mjs [--url ...]` | MCP 冒烟（initialize/tools/list/status/say） |
| `node tools/mc-hle-score.mjs --all` | MC-HLE 档位统计（像人率/可行率/0 档） |
| `node tools/look-stats.mjs` | 统计真人视线采集（`%TEMP%\\dshmc-look.jsonl`） |
| `node tools/trace-stats.mjs --json` | 语料统计：目标/失败/攻击质量/卡死/昼夜/**死亡/重生次数**（P6） |
| `node tools/trace-dataset.mjs [--out f]` | 语料 → 单步样本 JSONL（P5 学习闭环数据集） |
| `node tools/test-trace-stats.mjs` | trace 两工具 fixture 自测（CI 可跑，18 项） |
| `node tools/trace-train.mjs [--dir ...]` | trace → 时间切分 + 逻辑回归；规则基线与 `--fail-if-worse` 上线门禁 |
| `node tools/test-trace-train.mjs` | trace-train 合成语料自测（46 项，含规则基线/宏指标/策略导出） |
| `node tools/eval-run.mjs [--check|--write]` | MC-HLE 评估运行器（报告/门禁，`--json`） |
| `node tools/test-eval-run.mjs` | eval-run fixture 自测（78 项） |
| `node tools/talk-stats.mjs [--dir P:\MCS]` | M3 聊天统计：回复率/误触发率（读 dshmc/say_memory.json） |
| `node tools/test-talk-stats.mjs` | talk-stats fixture 自测（7 项） |
| `node tools/eval-sheet.mjs [--out f | --score f.jsonl]` | M5 盲评工作表生成/人工档位统计 |
| `node tools/test-eval-sheet.mjs` | eval-sheet fixture 自测（11 项） |
| `node tools/longrun-report.mjs --json-file <f>` | 长跑审计：trace-stats JSON → Markdown 报告（结论人工补） |
| `node tools/test-longrun-report.mjs` | longrun-report fixture 自测（10 项） |
| `node tools/audit-diff.mjs --before a.json --after b.json` | 两次长跑审计对照（死亡/no-path/失败/policy 占比） |
| `node tools/test-audit-diff.mjs` | audit-diff fixture 自测（9 项） |
| `node tools/launch-client.mjs ... --brain` | 人工旁观用客户端（默认不启客户端半边） |
| `node tools/stop-client.mjs --wait 15000` | 只按窗口标题白名单关客户端 |
| `node tools/selfhost.mjs start\|status\|stop\|backup\|list` | S 模式：复制本地存档起 vanilla 隔离服（127.0.0.1，RCON 停服），`--bot` 自动拉起 SakuraBrain，Mineflayer/玩家可加入 |
| `node tools/behavior-bench.mjs --dir ... --last-min 120` | M5' 客观记分卡：死亡/小时、no-path、攻击/结果成功率、idle 占比；关键项不达标退出 1 |
| `node tools/client-bot-bridge.mjs --port 18767` | M6.2：客户端 mod（BridgeClient）↔ SakuraBrain 的本地 HTTP 桥；状态→Body Contract→commands |
| `node tools/yggdrasil.mjs login\|list\|refresh\|validate` | LittleSkin/Yggdrasil 多账号；token 存 `.data/yggdrasil/accounts.json`（gitignored） |
| `dotnet run --project tools/mlp-cs -- ...` | C#/.NET 11 多线程 MLP 训练（CPU 对照；**工具链不用 JS**）；输出 `.data/mlp/model.json` |
| `python tools/mlp-gpu/train.py --selftest` | PyTorch XPU（Arc B580）离线训练 raw-input 混合头；导出 Java 可读 model.json |
| `/dshmc menu` | 游戏内可点击聊天菜单（原版客户端可用；状态/群体/MLP/LLM/审计） |
| `/dshmc swarm start <n> \| stop \| status` | 服务端 100 bot 仿真（只观察指标；测试服优先） |

## mc-bot（LEGACY，2026-12-03 冻结）

> **不要在这里继续加功能**：M6 运行时已改为纯 Java（`body/mlp/swarm`）；`mc-bot/` 只作为 Mineflayer/Body Contract 参考。
> 新代码不要调用 `.mjs` 作为游戏运行时；C#/Python 只做离线训练工具。

- `mc-bot/` 是 **M6.2 参考原型**：Mineflayer 无头客户端 + Body Contract v1 + `brain/` 决策核；不进入构建/运行路径。
- 跑法（仅参考）：`cd mc-bot && npm install`；`npm test`；`node test/local-connect.test.mjs`（需 `.data/vanilla-server` 在 25665）。
- 坑：Mineflayer 1.21.1 的 `bot.inventory.items()` 是**函数**不是数组；`placeBlock` 目标格必须是**空气**且下方有支撑；刚挖过的格会收到 stale air update；`hideErrors:true` 可压 registry 噪音。

## 验证与门禁（改完必跑）

- M1 修复（2026-12-02）：`BrainRunner.WANDER` 连续 2 轮选不出目标 → `tryWanderUnstick`/`findSafeSpot`；120s 内第 2 次死亡 → 强制换 64 格安全点并 setHome。自检 `wander-no-target`/`respawn-safe-loop`（e2e ALL 73，默认 67）。
- 夜间（2026-12-03）：`NightSafety` 纯判据 + `NightShelter` 世界落地（有顶/挖壁龛/4 格掩体/分段返航）；自检 `night-shelter`/`phantom-guard`。
- 嵌入运行时（2026-12-03）：`body/`（Java Body Contract）、`mlp/`（Java 推理）、`swarm/`（100 bot）；`/dshmc menu`/`swarm`/`mlp`；JS `mc-bot/` 冻结为 LEGACY。
- 自主性（2026-12-02）：`Social.shouldFollow` 只在“闲着 + 玩家在动 + 距离>4”时跟；她做事/玩家站着不动时继续自己的目标（修“只会跟着玩家”）。

```bash
node tools/test-astar.mjs      # A*（含预算回归）
node tools/test-brain.mjs      # 决策纯函数
node tests/run-all.mjs         # 插件侧 6 套（LEGACY 代码的测试，仍作为回归）
node tools/check-linkage.mjs   # 联动 8 项（版本/配置键/词汇/动作契约/字段/import/SELFTEST/端口）
node tools/test-trace-stats.mjs # trace-stats / trace-dataset 的 fixture 自测
node tools/e2e.mjs --quick --fresh                 # L1 安全集（干净世界；测试世界被场景改脏时用 --fresh）
node tools/e2e.mjs                                # L2 全量 73 场景（会改世界，只 testserver；默认跳过 6 个慢场景跑 67）
node tools/e2e.mjs --dry-run --quick --dir P:\MCS --yes   # 真服只看计划
```

## 坑（全部实测，按主题）

### 服务端 tick

- **服务端 tick 上的同步工作必须有预算**：A* 无上限时单次 570ms → `Can't keep up! 41 ticks behind`，
  单人世界里等于玩家「按键要按住一两秒」。现在 12ms 硬预算。
- **假玩家缺半个 tick**：真实玩家由 `ServerGamePacketListenerImpl.tick()` → `doTick()` 驱动
  `Player.tick`/`aiStep`（原版拾取/饥饿/回血/药水）。假玩家 connection 是壳子，必须
  `FakePlayer.tick()` 里手动 `doTick()`。探针：`aiStep` 计数应每 tick +1。
- 死亡后必须**原地复活**（`BrainRunner`）：`PlayerList.respawn` 会换成普通 ServerPlayer，丢子类与引用。
- 反射动作（FLEE/MOVE_AWAY/SURFACE/STOP）必须在服务端实现，否则濒死时每 500ms 空转。

### 移动 / 拾取

- A* 只到方块中心（`NODE_REACH=0.75`），**最后 1~2 格必须精走**（`ServerActions.approach`）。
- 原版拾取盒 `AABB inflate(1.0,0.5,1.0)` ≈1.42 格；判据用 1.1 + 精走。
- 拾取/挖掘这类有明确目标的状态机开始时，先 `stop()` 掉旧路径（否则一边捡一边走远）。
- 只走路不挖的执行层必须用**纯空气路径**（`findAirPath`）；挖穿路径走不了、且会把可站判定带偏。
- **合成步骤要拓扑排序**：`plan.steps()` 的插入顺序不可逆（反转会先做 stick，而它要木板）；
  木板要按"原木最富余的木材种类"选，任意 `*_log` 统一归一到抽象 `oak_log`。
- **容器/熔炉操作要 4.5 格交互距离**：找容器 8 格，但操作超 4.5 格返回 `too-far`。
- **熔炼是状态机**（`brain/Smelt.java`），由 `FakePlayer.tick()` 每 10 tick 推；脑关掉也能烧完。
- **低血进食反射**（`low_hp_eat`）：hp<10 + 有食物 + 怪≥6 格 → 先吃；`eatSomething()` 里
  `isUsingItem()` 时直接返回 true，否则每 500ms 重开进食、永远吃不完。
- **掉落物在坎下**：A* 每步只允许 ±1 格落差；`Pickup` 在 dy<-1.5 且水平 ≤4 格时改用
  `approach()` 走过去靠重力下去（e2e pickup 曾因此超时）。
- **寻路危险代价**（AStar）：岩浆默认禁行（+25/格才在搭桥模式允许）；DAMAGE 类 +12/+15；
  邻接岩浆 +30 / DAMAGE +6 / 水 +3（+0.5 格余量）。有水仍不可通行。
- **搭桥**：只有背包里有不可燃方块才开 `allowBridge`；`bridgeIfNeeded()` 走到"下一步脚下是岩浆"
  就先铺一块（UP/N/S/W/E 五个依附面），下一 tick 再踩；没材料就放弃这条路。
- **风险启动门槛**（`Decide.riskGate`）：夜里/hp<8/food<8 时不开始长途采集/探险，
  改成 吃 → 回家（anchor 优先）→ 待着；决策 `rule=risk_gate:<goal>`。
- **自检给物品别依赖背包空位**：背包可能被真实游玩塞满，`inventory.add()` 会静默失败；
  smelt 场景改为直接给熔炉方块实体装料（原矿+煤），不再经过背包。
- **自检场景必须从静止开始**：`SelfTest.begin()` 统一 `stop()+stopApproach()+Pickup.reset()+Smelt.reset()`，
  否则上一场景的路径会把人带走（smelt 曾因此超时）；`findSpotNextTo()` 按环扩到 3 格，
  否则连续场景把脚边放满后报 `no-space`（store 场景踩过）。
- **存箱是维护决策**（`BrainRunner.storeIfNeeded`）：可存 ≥32 或空槽 ≤2 且有 8 格内容器 → 先存；保留量见 `docs/DSH/存箱_261129.md`。
- **K3 记忆**：`<gameDir>/dshmc/memory.json`（death 16 / container 32 / resource 64）；
  存箱目标 = 先扫 8 格，再查记忆 40 格内容器；死亡/挖到资源/容器交互时写入。
- **跑**：剩余路点 ≥8 且不跳、血 ≥10、饱食 ≥7、`behavior.sprint` 开 → 步幅 0.22→0.32 并 `setSprinting(true)`。
  自检看 `sawSprint`，在场景开始时 `resetSprintStats()`；**`walkTo` 不能重置它**（脑每 500ms 重规划会清掉标记）。
- **自由视线**：走路 = 行进方向 ±6° 扫视；站着 = **固定基准朝向** ±3°（不能每 tick 拿当前朝向当基准，
  偏移会累计 → 看起来一直转圈，实测踩过）；挖/攻击用 `holdLook` 锁 400~600ms。
  freelook 偶发 `pitchRange<1` 是 flake（重跑即过，实测 0.8→38.2），不要为它改判定阈值。
- **目标承诺**：`behavior.minCommitMs`（默认 4000）；承诺期内不换目标，rule 前缀 `commit:`。
- **方块交互**：`ServerInteract.useBlock / useBlockEmptyHand`（通用右键）、`interactablesNearby`；
  `/dshmc use <x y z> | sleep | interact`。门在 A* 里可穿过，执行层 `openDoorOnPath()` 自己开
  （按列 1.5s 节流），`canStandAt` 允许门格。
- **种田**：`/dshmc farm [status|stop]`；`Farmer` 状态机（锄地/挖中心倒水/播种/骨粉催熟/收割），
  收完结束不循环。**假玩家服务端 `useItemOn` 倒水一直 PASS** → 兜底为"耗 1 水桶 + 直接放水 + 换空桶"
  （唯一一处绕过原版交互，已记）。水桶只能放进可替换格：先挖空中心再倒。
- **盖屋**：`/dshmc build [status|stop]`；`HouseBuilder` 状态机（选址/备料/逐块右键放置/门/屋顶），
  建成后把 home 锚点设到屋子中心。只支持平地 5×5、门朝北、材料不够不开工。
- **陪伴第一课**：`Social.decide` 纯函数（16 格内注意；有执念先做事；久别/初遇走近；否则看一眼）；
  `BrainRunner.socialIfNeeded` 只在她闲着时接管，`rule=social:notice|reunion`、`basis=social`；
  `social` 记忆（`Memory.notePlayerSeen/lastPlayerSeen`）；`/dshmc player` 看最近玩家/上次见面。
- **陪伴第二课**：`Social.decideTogether`（他动→跟 4 格；他停 ≥8s→蹲旁边陪；挖到矿→拿去给他看）；
  `rule=social:follow|sit|show`；`shared` 记忆（一起经历）+ `/dshmc player` 显示"最近一起"；
  蹲姿用 `setShiftKeyDown`，除 SIT_WITH 外的动作都会取消。
- **睡觉**：夜里 + 无怪 + 有床 → 维护决策 `maintenance:sleep`；假玩家可能不被原版 sleepStatus
  统计，5s 未跳夜就手动推进（日志写明）。
- **MCP server**：`POST /mcp`（initialize/tools/list/tools/call：status/say/goto/stop/memory/chest_list）；
  `goto` 只是给目标，脑仍会按自己目标做事（要接管先 `/dshmc brain off`）。
- **e2e 分层**：`--quick`=安全集（不改世界）；全量=改世界+重启，只在 `.data/testserver`。
  真服任何 e2e 都要 `--yes`；全量还要 `--allow-world-changes`；快照在**停服之后**做，回滚用 `world-restore`。
  快照按 `server.properties` 的 `level-name`（测试服是 `testworld`，不是 `world`）。
- **测试服必须和平**：mob 会把自检打断（史莱姆打死她 → 13 场景全红）。properties 里
  `difficulty=peaceful` + e2e 启动后再发一次 `difficulty peaceful` / `gamerule doMobSpawning false`。
- **删了 motives.json/memory.json 后必须清内存**：`MotiveStore.load()` / `Memory.load()` 里
  "文件不存在就 return" 会把旧执念/记忆留在内存（真实服上出现"同一目标失败 415 次"就是这个）。
- **拉杆要贴地放**（`FACE=FLOOR`）：默认 wall 拉杆挨着空气，旁边放门会把它弹掉（selftest 曾踩）。
- **动机也要吃失败退避**：`Decide` 动机层检查 `blocked`（否则执念每 500ms 重选、失败 415 次）；
  `BrainRunner` 的退避按目标到期解除、时长 10s→20s→40s→80s→封顶 120s（`BLOCKED_UNTIL`）。
- **walkTo 的「已经在目标位置」要带垂直判定**：目标低 1 格时水平 proximity 会误判到达，台阶永远走不下去；
  现在要求 `|goal.y-p.y|<0.6`；下台阶后执行层再 `setPos` 把脚放下（服务端假玩家没有重力）。
- **A* 相邻目标返回空路径**（2026-12-01 修）：起点本身就在到达半径（distSqr≤2）时 `buildPath` 去掉起点是空列表，
  调用方当成“找不到路”；已补一个目标节点。`stair-mine` 曾因此永远走不过去。
- **探索（2026-12-01）**：`BrainRunner.exploreUnknown`（12 方向找最近未访问区块，写 `探索@x,z` 路标），
  WANDER 选点优先没去过的区块；`/dshmc explore`；自检 `explore-unknown`。见 `docs/DSH/探索_261201.md`。
- **整理（2026-12-01）**：`server/Tidy`（找箱子→走过去→`storeSurplus` 反复存，3 轮无存货收工），
  `/dshmc tidy`；自检 `tidy`。`reset()` 不能清 `moved`（收工后要留 stats）。见 `docs/DSH/整理_261201.md`。
- **阶梯矿道（2026-12-01）**：`Miner` 支持挖台阶/竖井到脚下矿，见 `docs/DSH/阶梯矿道_261201.md`；自检 `mine-down`。
- **基础层（2026-12-01）**：`brain/Schedule`（时段/目标槽/权重，`/dshmc plan`）、
  `brain/Exploration`（已访问区块+路标，`<gameDir>/dshmc/explored.json`，`/dshmc explored`）、
  `ServerActions.bridgeAhead/digStairDown`（`/dshmc bridge`）；学习/评估：`tools/trace-train.mjs`、`tools/eval-run.mjs`。
  自检 `daily-plan` / `bridge-ahead` / `stair-mine` / `explore-unknown`（38→39）。见 `docs/DSH/基础层_261201.md`。
  Schedule 权重已接进 Decide（`Goals.chooseGoal` 带 phase；白天偏好 ×1.25、夜里禁项 ×0.5，反射/动机不变）。
- **感知（墙面/坠落）**：`server/WallProbe` 每 150ms 采样（3×3×(2n+1) + 头部 16 条 ±60° 16 格扇形射线），
  计算在独立 daemon 线程；正面 ≥5 条命中判有墙，`/dshmc probe` 可看；走路卡住时墙高≥2 先垫上去。
  `bridge/FallProbe` 做 3×3 垂直落点探测与坠落伤害（水0/干草蜂蜜0.2/床0.5/细雪0.8），
  A* 用 `hp-8` 预算过滤安全掉落并加代价（缓存 key `${x},${z},${y},${budget}`）。
  自检 `wall-probe` / `fall-guard`；单测 `FallProbeTest` 覆盖用户给的 8.1 矩阵。
- **溺水自救（2026-12-01，长跑审计后修）**：MCS 2 小时审计里 45 次 death 主因是
  `reflex=drowning` 卡在 (16,61,-20) 反复溺水（187 次）。`ServerActions.swimUp` 现在
  **先挖头顶 1~4 格的实心（冰/叶子/船底）→ 上浮 → 横向找上方能透气的列**，不再只 `move(0,0.35,0)`。
  自检 `drown-escape`：水下一格 + 头顶冰块，要求真的出来（头格不是水），约 3s PASS。
- **反编译核对（2026-12-02）**：`tools/decompile-mc.mjs` 用 Vineflower 反编译本地 NeoForge/official jar 到 `.data/mc-src/1.21.1`；
  已核对：苦力怕 `SwellGoal`（9/49 距离²、30 tick）、`Level.isNight`（skyDarken 缓存）、`Player.attack`（冷却缩放/横扫）、
  `Inventory`（36+4+1=41 槽）。见 `docs/DSH/MC源码_1.21.1.md`。
- **战斗节奏（2026-12-02）**：`server/Combat` 按武器表选剑>斧>空手，`ready` 等冷却满（剑 1.6 攻速 ≈0.62s）
  才 `p.attack()`（满伤害+横扫）；冷却没好返回 wait，不再每 500ms 空挥。ATTACK/HUNT 都走 `attackPaced`；自检 `combat-pacing`。
- **战斗走位（2026-12-02）**：冷却没好且近战怪贴脸（≤2.6 格）→ `Combat.shouldKite` + `retreatStep` 后撤 2 格等冷却；
  骷髅/苦力怕不套用（远程要贴、苦力怕先逃）。自检 `combat-kite`（纯判据）。
- **自动穿甲（2026-12-02）**：`ServerInteract.equipArmor` 按材质换每槽最佳，死亡复活后 30s 内自动穿回；
  **扫描只取主背包 0–35 槽**（`getInventory` 容器包含 36–39 装备槽，扫全量会反复“穿同一件”）。自检 `armor-equip`。
- **床与睡眠（2026-12-02）**：3 羊毛 + 3 木板可合成任意颜色床（`ServerCraft` 羊毛归一 `wool`、按羊毛颜色选 `<color>_bed`）；
  夜里 `computeSleep` 用 **dayTime 判夜**（`Feature.isNight` 在 flat 世界恒 false 的坑）；缺羊毛时 HUNT 优先找羊。
  自检 `bed-craft` / `sleep-night`。
- **跟随协助（2026-12-02）**：玩家 16 格内、玩家 hp<14、她 hp≥12、怪离玩家≤10 → `social:assist` 帮忙打；
  `Social.shouldAssist/followSprint` 提供纯判据；自检 `follow-assist`。
- **情绪（2026-12-02）**：`brain/Mood`（害怕/开心/孤单/平静，事件驱动+衰减）；受伤/死亡/玩家远近都会变；
  `/dshmc mood` 可看，说话上下文带上心情；自检 `mood-state`。
- **熟食（2026-12-02）**：`Plan.SMELT` 加生肉→熟肉；`maintenance:cook` 每 10 分钟、有生肉+熔炉时烤肉，`eatSomething` 优先熟食/面包；自检 `cook-meat`。
- **基地维护（2026-12-02）**：`Memory.campBuilt` 记住"摆过基地"，设施被拆后 `BaseCamp.repairNeeded` 触发 `maintenance:camp` 补摆；
  自检 `camp-repair`。
- **跟随时补光（2026-12-02）**：夜里玩家脚下**方块光=0** 且她有火把 → 在玩家旁边 2 格插一支（`HomeLight.placeTorchAt`，
  8s 节流）；自检 `torch-player`。
- **人类式露天基地（2026-12-02 用户口径）**：`server/BaseCamp` 在 home 附近摆**大箱子(2)+熔炉+工作台+床+篝火**，
  完全露天不盖墙；缺材料先合成；完成后 home 设为基地中心。`maintenance:camp`（白天/材料够/家里没有设施）+
  `/dshmc camp [status|stop]`；自检 `base-camp`。见 `docs/DSH/战斗与基地_261202.md`。
- **不做自动建设（2026-12-02 用户口径）**：人类不会自己盖要塞；她**不再自动围庇护所/盖屋**（手动命令保留给调试）。
  夜间靠：① 跟着人（24 格内优先跟随，见 followIfNeeded）；② 插火把。见 `docs/DSH/火把与跟随_261202.md`。
- **火把安全区（2026-12-02，wiki 实测）**：方块光按**曼哈顿距离**每格 -1；火把亮度 14。
  Java 1.18+ 敌对生物生成要求**方块光照 = 0**（且内部光照 ≤7），所以单支火把在曼哈顿距离 ≤13 的范围内
  （地面层 ≤12 格）都安全；保守按"内部光照 ≥8"算则半径 6 格（地面 5 格）。
  `HomeLight.startAround` 在玩家周围 6/12 格四方向放 8 支，覆盖约 25×25 地面；自检 `torch-around`（8/8 放置）。
- **死亡回收（2026-12-02）**：死后记下死亡点（`Memory.lastDeath`），16 格无怪且 ≤64 格时
  `maintenance:recover` 回去捡掉落装备（掉落物 5 分钟消失）；`startRecover/clearRecover/recoverIfNeeded` 供自检；
  自检 `death-recover`。
- **低血找吃的（2026-12-02）**：hp<14 且 food<18、背包没吃的、怪>8、白天 → 反射 `low_hp_hunt` 直接 HUNT
  （食物<18 不会自然回血，光站着好不了）。
- **走不动自救（2026-12-02 03:25 实测）**：她卡在 4 格深的坑里 30+ 分钟，WANDER 每段都 ok=true 但 moved=0，
  return_home no-path。现在 WANDER 记录每段起点，连续 3 段没动 → `tryWanderUnstick`：有方块先垫高，
  没方块挖开头顶/前方；自检 `wander-unstick`（3 格深坑+8 圆石 → 垫高出来）。
- **重生点被怪围（2026-12-02 02:07 实测）**：zombie 围着出生点，4s 无敌+flee 失败 → 连续死 3 次。
  现在：无敌 8s；flee 失败时 `ServerActions.findSafeSpot`（8~40 格环形找能站、10 格无怪的点）
  传送到安全点，并把家挪过去；自检 `respawn-safe`。
- **夜间判定别用 Feature.isNight**（2026-12-02，已按反编译源码核对）：`Level.isNight()` = `!hasFixedTime() && !isDay()`，
  而 `isDay()` 用的是**缓存的 `skyDarken < 4`**（tick 里才更新）。`setDayTime(18000)` 后同一 tick 查 `isNight()` 仍是旧值 → false；
  下界/末地 `hasFixedTime()` 恒 false。维护决策统一用 dayTime（`ServerLevel.getDayTime()%24000` 判 13000~23000）。
  反编译工具见 `docs/DSH/MC源码_1.21.1.md`（`node tools/decompile-mc.mjs`）。
- **幻翼（2026-12-02 真服死亡归因）**：凌晨 3 次死亡由 phantom+zombie 造成；`FLEE` 搜索半径从 12 扩到 24。
  夜间不再自动围庇护所，靠跟随人 + 火把（见 `docs/DSH/火把与跟随_261202.md`）。
- **死亡归因（2026-12-04）**：`Trace.event("respawn")` 增加 `cause`，`trace-stats` 输出 `deathCauses`，`longrun-report` 显示死亡原因分布；日志同时有 `[DEATH] cause=...`。：`BrainRunner` 死亡时记 `[DEATH] cause=<damage msgId> pos=... streak=...`，M1 审计可区分 Phantom/Zombie/Skeleton；旧版没有原因。
- **低饱食打猎（2026-12-04）**：新增反射 `low_food_hunt`：food≤10、没食物、怪>8、白天 → 主动 HUNT；旧逻辑要等 hp<14 才触发，审计 #4 实测 food=10 时她还不找吃的。
- **return_home 目标 y（2026-12-04）**：GOTO 分段落点只给 x/z；旧代码用 `p.getY()` 当目标高度，山坡/坎上 A* 永远 no-path（审计 #2/#4 的 81 次 return_home）。现在用 `groundYAt()` 取目标列最高可站立 y。
- **canSeeSky 是异步天空光，不是高度图（2026-12-03 实测）**：`BlockAndTintGetter.canSeeSky` = `getBrightness(SKY)>=15`；
  `setBlockAndUpdate` 放完顶盖同一 tick 里仍可能返回 true。`NightShelter.covered` 用「头顶 2 格实心 ∨ !canSeeSky」兜底；
  `phantom-guard` 自检的 `canSky=1` 就是证据。不要用 `canSeeSky` 给刚放/刚挖的方块做同 tick 判定。
- **P0-1 木板选择（2026-12-04）**：`CraftChooser` 先按现有原木选木板种类，没有原木才退回木板；修 `ServerCraft` 的 “jungle_planks x2 + oak_log x2 → 选 jungle_planks 必失败” 死循环；`CraftChooserTest` 4 项。
- **P0-2 重建落点（2026-12-04）**：`SwarmRuntime` 重建被 /kill 的 bot 时先 `surfaceNear` 找可站立点，保留旧 home，不再用死亡坐标生成到墙里。
- **M8 客户端启动（2026-12-04）**：修 `tools/launch-client.mjs`：补 `ROOT`、`USERNAME` 改 let，已能启动 NeoForge 客户端并进本地测试服；但自动打开聊天/点击菜单未成功（输入焦点问题），真实菜单验收仍需人工或桌面自动化补。
- **M7 100-bot 60s + mobs（2026-12-04）**：测试服 100 bot + zombie/skeleton，60s：alive=100/100、deaths=0、ATTACK=406、resources.food=1、无 `Can't keep up`；攻击自动换武器/打猎链路有效。
- **MLP 空手 use（2026-12-04）**：`SwarmAgentBody` 过滤 MLP 的 `use`：主手空时清零，避免整群站着空挥/空用；测试服 100 bot 30s 的 actionHistogram 从 `use:1026` 变为 `use:0`。
- **M7 100-bot 70s（2026-12-04）**：测试服 100 bot 70s：alive=100/100、deaths=0、failures=0、decisions=4592、avgPairDist=57.1、resources{}、无 `Can't keep up`；动作里 `use` 1026 次（MLP 合成模型偏 use，已记）。
- **M7 指标（2026-12-04）**：`SwarmMetrics.global` 增加 `resources`（logs/planks/cobble/tools/food/torches）与 `resourceTotal`；状态/JSONL 可直接看全局资源积累。
- **M7 防御/食物（2026-12-04）**：攻击前按 `_sword`→`_axe`→`_pickaxe` 换武器；饱食<14 且背包没食物时主动打附近动物（`hunt`）。测试服 20 bot + 僵尸/牛 20s：0 死，ATTACK 77 次。
- **/kill 后复活（2026-12-04）**：被 `/kill` 的假玩家可能 `isRemoved=true` 且不再 tick；`SwarmRuntime.tick` 检测到 removed 就清旧 PlayerList 条目并按同名重建（避免重复 000/016），普通死亡走 `respawnIfNeeded`。
- **服务端 100 bot 压测（2026-12-03）**：`SwarmRuntime` 100 个 ServerPlayer；MCS 真服实测 100 bot（名字 `000`…`099`）+ Sakura，`nofreeze` maxGap=67ms、进程约 4.8GB、0 死/0 失败。
  `max-players=65535`、JVM `-Xms4G -Xmx10G` + G1/Aikar flags；动作每 bot 1–2s 错峰；100 个 A* 不要同时跑。
  蜂群名字从 `000` 开始（`-Ddshmc.swarm.prefix` 可加前缀）；MCS 100 bot 实验期间不要跑 M1 长跑审计。
- **合成模型会整群站桩**：raw-input 合成模型对所有服务端近似特征可能全输出 idle；`SwarmAgentBody` 连续 2 次 idle
  后启发式接管 8s。正式训练必须用真人 raw-input 数据；**F9 → 调试 → 原始输入采集** 即可开关（写入 `config/dshmc.json` 的 `debug.recordInput`，不必再加 JAVA arg）。
- **蜂群掉坑/仰头（2026-12-03 实拍修）**：MLP 的 pitch 增量会累积到 85° → 非攻击/使用时把 XRot 拉回 0；
  `SwarmPlayer` 移动 4 秒无水平进展就 `findSafeSpot(32)` 传送自救，且优先回到**同一列地表**（不再换到洞穴里）；
  出生网格间距 2→4 格，避免 100 个挤成一团；`SwarmAgentBody` 增加资源链：原木扫描 → 空手 gather → 木镐 craft → 石头 mine → 石镐/石剑。
  MCS 100 bot 实测：40s 内 craft 19 / mine 212 / gather 27，items 315，98/100 存活；`nofreeze` maxGap≈72ms、进程约 4.8GB。
- **状态摘要（2026-12-02）**：`/dshmc stats` 一行输出 hp/food/pos/home/policy/sword/torch/cobble/log/shelter/light；
  自检 `stats`。长跑监控用，不改世界。
- **做剑（2026-12-02）**：没铁/石/木剑时，有 ≥2 圆石 + ≥1 木棍 → `maintenance:craft-sword` 直接合成石剑；
  战斗中空手会先换剑（attack 伤害 1 → 石剑 4）。自检 `craft-sword`；**MCS 真服实测 00:48**
  `[CRAFT] stone_sword x1 made=1 before=0 after=1`（给 4 圆石 + 2 木棍后自动触发）。
- **点灯（2026-12-02）**：`server/HomeLight` 支持 home 四方向（`/dshmc light`）与
  `startAround(玩家周围 6/12 格 8 支)`；`maintenance:light` 夜里优先在**玩家附近**点灯；自检 `home-light`。
  安全区计算见 `docs/DSH/火把与跟随_261202.md`。
- **home anchor（2026-12-01）**：启动时若 motives 没有 anchor → 自动设到世界出生点；`/dshmc home [set]`；
  自检 `home-anchor`。没有 anchor 时 `return_home` 实际没有目标（审计发现的死亡循环背景之一）。
- **M4 混合策略（2026-12-01）**：`server/PolicyRuntime` 读 `dshmc/policy.json`，只接管 `survive`，
  动作白名单 ATTACK/FLEE/EAT/IDLE，失败回退规则；`/dshmc policy [reload|on|off]`；自检 `policy-hybrid`。
  2026-12-01 23:49 已把导出的 `policy.json` 放到 `P:\MCS\dshmc/` 并启用（日志 `[POLICY] 已加载`）；
  没有 policy.json 时行为等同纯规则。见 `docs/DSH/策略上线_261201.md`。
- **库存（2026-12-01）**：`/dshmc stock`（16 格内最近容器，`ServerInteract.stockSummary` 聚合 itemId×数量），
  自检 `home-stock`；M1「家里有食物与材料库存」的可观测入口。见 `docs/DSH/库存_261201.md`。
- **战斗/逃生（2026-12-01 审计第 2 批）**：hp≤12 且怪<10 → 先逃；**苦力怕按膨胀判据**（源码 `SwellGoal`：
  3 格内开始膨胀；膨胀后 >7 格或断视线才降温，退 2 格没用 → `Combat.creeperDanger` 撤到 10 格）；
  `fleeFrom` 长距离无路时试 5 格短逃，再不行**垫高**（近战怪打不到）；`HUNT` 没动物时扩大到 48 格。
- **死亡循环（2026-12-01 深夜实测：20 分钟 12 次）**：重生点正好是怪群 → 复活立刻被打 → 再死。
  现在重生后给 **4s 无敌** + 若 24 格内有怪立刻 `fleeFrom` 先撤；战斗阈值也提高到 hp>16 才打。
  根因仍是 base/spawn 不安全：motives 没 home anchor，重生点=世界出生点。
- **shelter 放墙"方向性失败"根因=站位贴边**（2026-12-01）：她站在方块边缘时，自己的 AABB 与相邻要放的墙块相交，
  `useItemOn` 放方块失败（built 在 6~8 抖动、看起来像方向问题）。修法：`Shelter.start` 先 `teleportTo` 方块中心再放。
  修复后可稳定搭 8 面墙 + 5 块顶（13 格，12/13 已够用）。
- **避难所（改为手动调试）**：`server/Shelter.java` 仍在，但**不再自动触发**（用户口径：真人不会自己盖要塞）。
  只保留 `/dshmc shelter [status|stop]` 与自检 `shelter`。夜间靠跟随+火把，见 `docs/DSH/火把与跟随_261202.md`。
- **观测 / 数据集**：`trace-stats` 有攻击质量/卡死 streak/昼夜/每目标 Top3 失败/`--json`；`trace-dataset` 把语料导成单步样本（state/action/result）。`test-trace-stats.mjs` 用临时 fixture 自测，CI 可跑。语料口径：`ok` 只是动作返回成功；决策每 500ms 一条而 result 只在动作结束出（大量未配对）。
- **院子（2026-12-01）**：`server/YardBuilder` 5×5 围墙 + 南面门洞（23 列×2 层，`/dshmc yard`），
  自检 `yard`（含 `homeSet=1`）；**收工时把 home anchor 设为院子中心**；`reset()` 不清 `placed`。见 `docs/DSH/院子_261201.md`。
- **长期动机（2026-12-01）**：`motive-24h` 自检把执念 `adoptedAt` 改成一天前，存盘→重载后动机层仍认它
  （M2「动机能保留 24h 自主目标」的可验证证据；动机文件仍是 `<gameDir>/dshmc/motives.json`）。
- **关系量化（2026-12-02）**：Say.familiarity 每回一句 +1，随 say_memory.json 持久化；`/dshmc talk status` 显示；
  `/dshmc player` 也显示熟悉度；talk-persist 断言跨重启不丢。见 `docs/DSH/关系量化_261202.md`。
- **聊天统计（2026-12-01）**：Say.chatStats() 记 seen/addressed/replied，随 say_memory.json 持久化；
  tools/talk-stats.mjs --dir P:\MCS 读回复率/误触发率（真实回复为"发出前乐观计数"；MCS 要部署后停服一次才落盘）。
- **多轮对话（2026-12-01）**：`Say.dialog` 保留最近 6 条"他/樱"对话并拼进 prompt，`chatExchanges()` 记轮数；
  自检 `talk-memory`；**`say_memory.json` 跨重启保留**（停服 save / 启动读），自检 `talk-persist`。
  见 `docs/DSH/对话记忆_261201.md`。
- **接话（P4）**：`ServerEvents.onChat` → `Say.onChat`；所有聊天记进 10 条环形缓冲，
  只在被点名（Sakura/樱）或问句（?/？/吗/在吗）时回；普通闲聊只记不说；自己的话忽略；
  `/dshmc talk reply on|off`（写 `llm.json` 的 `replyToChat`）。自检 `talk-reply`。
  聊天内容会进 prompt，没有强隔离（注入风险已知）。
- **骑乘**：`server/Riding`（`/dshmc ride <boat|horse|pig> [距离]`）。自检 `ride`（猪）与 **`ride-boat`（船，12 格）** 都有。**服务端没有客户端输入包**：
  喂 `p.zza` / `Boat.setInput` 都无效（马/猪/船实测原地不动）。只能**每 tick 沿朝向直接 setPos
  驱动坐骑**（前方两格必须可通行，否则停下）；上下坐骑仍走真实 `startRiding/stopRiding`。
  自检 `ride`：带鞍的猪 + 胡萝卜钓竿走 16 格。
- **下矿**：`server/Miner.java`（找矿→走/挖台阶→挖→火把→回起点，240s），`mine_iron` 改走 `Action.mine`；
  **矿在脚下 ≥2 格 → 先挖阶梯矿道**（`stairToward` + `digStairDown`/`digDownOne`）；
  到点判定对"更低的节点"要求真的落下去（否则台阶永远走不动）。自检 `mine-down`。
  `/dshmc mine [ore|status|stop]`。**铁矿掉落是 `raw_iron` 不是 `iron_ore`**；自检 `mine` 要自己铺
  3×3 石台+走道并清掉附近残留矿（否则会找到旧矿卡住）。自检期间 `BrainRunner.setPaused(true)`
  暂停决策机，否则脑的 GOTO 会和状态机抢路。
- **农场循环**：`Farmer` 收完进 `REPLANT`（等 1.5s 捡种子再补种，没种子才收工）；
  田心写 `Memory.fields`（3 格去重）；`BrainRunner.farmIfNeeded` 白天/状态好/有种子时每 10 分钟
  巡记忆里 64 格内的田；3 小麦可做面包（`eatSomething` 兜底）。`/dshmc farm loop on|off`。
  自检 `farm-loop`。
- **爬坑搭高**：`ServerActions.startPillar/tickPillar`（跳→空中放脚下→再跳，最多 4 格）；
  站着被困（`isTrapped`）自动试，`/dshmc climb` 手动。**放块必须等脚离地 ≥1.0 格**，
  脚还在格子里时 `useItemOn` 会 FAIL（方块被自己占住）；失败也要退避，否则 50ms 刷日志。
  自检 `pit-escape`：坑深 2 格（测试服 flat 最低 -64，3 格会越界掉虚空）。
- **说话（陪伴第三课）**：`bridge/Say` + `brain/LLMProviders` + `brain/LLMProtocol`；供应商预设
  （deepseek/aliyun/siliconflow/doubao/zhipu/minimax/kimi/gemini/grok/openrouter/player2/
  openai/**unsloth**/custom），双协议（completions / responses，`protocol=auto` 用预设默认）。
  配置 `<gameDir>/dshmc/llm.json`（**不进仓库**；key 可用 `DSHMC_LLM_KEY`），异步线程、
  冷却 90s/每分钟 2 句/最近 5 句去重；`/dshmc talk status|reload|on|off|test`。
  **key 永不进日志**（状态只显示 set/unset）。
- **WANDER v2**：每段 15~35 格、70% 保持方向（±30°）、到点站 2~5 秒；拒绝 <5 格目标。
  **夜里只走 5~10 格**；连续失败 2 次降到 4~7 格；还找不到就原地待 20~30 秒（线上实测夜里 30 格目标的 A* 30ms 不够，10 分钟 89 次 no-path）。
  `findFeet` **先向下找地面再向上**（旧顺序会把闲逛目标定到树冠，no-path 到死）。
  暂停期间算成功，不算失败。
- **ATTACK 要验证**：>3.2 格先走近、`hasLineOfSight` 否则 `no-los`、打完血没掉 `attack-no-effect`。
- **石/矿必须先拿镐**：`destroyBlock` 没镐不掉落 → `no-pickaxe` 直接失败。
- **自检清理必须恢复地面**：house/farm 清理只清地上一片，脚下两层恢复石头/泥土；
  否则地上留 6 格坑，她掉进去 A* 上不来，后续场景全 no-path。
- **测试世界会被场景改脏**：L2 场景会挖坑/放岩浆/搭高台，跑多了 `walk/run/motives` 会在脏地形上莫名 no-path。`e2e --fresh` 会先删 testworld 重建（只在 testserver 用），比追每一处清理可靠。
- **测试服要 flat**：`.data/testserver/server.properties` 必须有
  `level-type=minecraft\\:flat` + 生成层配置；删 `testworld` 重建后仍生效。
- **外部启动的服 PID 不可信**：`testserver.mjs` 先用 RCON 探端口；外部服显示"（外部启动）"，
  `start` 不会重复起服。
- **A* 预算按距离给**：默认 12ms；远处 GOTO（>20 格）给 30ms、否则 15ms，否则整夜 no-path。
  GOTO 连续失败 3 次要**先走开 10 格再重试**（24 格的大目标在卡住处更搜不到）。

### 配置 / 语料

- **`UserConfig` 是手写白名单解析**：加字段必须同时改 **字段 + fromJson + toJson** 三处；
  只加字段会出现「配置文件写着 true、代码里永远默认 false」（trace 就这么白跑过一轮）。
- 语料开关：`config.debug.trace=true`（或 `-Ddshmc.trace=true`），落盘
  `<gameDir>/dshmc/trace/<world>/*.jsonl`；动机落盘 `<gameDir>/dshmc/motives.json`。
- **自检会抢 Trace 单例**：`Trace.forceForTest()` 把 writer 指向 `trace/selftest`，
  `clearForTest()` 必须**还原生产目录并重启 writer**；否则在正式服跑一次 e2e，正式语料就永久停写
  （日志一切正常、只是没有新行 —— 实测抓到过一次）。

### 热更 / 结构变更

- 只能改**方法体**；加字段/改方法签名必须重启（`build-mod` 会打印"结构变更"）。
- 客户端/服务端 jar 里**同 modid 只能一份**（重复 jar 会导致事件重复注册、按键卡住）。

### 安装 / 网络

- `maven.neoforged.net` 本机直连超时；installer 用 `--mirror https://bmclapi2.bangbang93.com/maven`。
- 装完后 `--server-jar` 的 starter 从 GitHub 下载会被 PKIX 挡；用 `curl.exe` 下后覆盖 `server.jar`。
- Java 必须 `-Djava.net.preferIPv4Stack=true`（本机 IPv6 不通，curl 会回落所以看着正常）。
- Windows 写文本：源码/配置用编辑工具或 `[IO.File]::WriteAllText(...,UTF8 no BOM)`；
  `Set-Content -Encoding utf8` 会带 BOM，javac 报"非法字符 \ufeff"。

### 服务端类加载

- 服务端可达路径**不要 import 客户端类**（`ChatCommands` 内含 `Minecraft`，已用 `FMLEnvironment.dist` 隔离）。
- 假玩家的 `placeNewPlayer` 会建真实 `ServerGamePacketListenerImpl` 包住假 Connection，但没有 netty 循环 tick 它。

### 进程

- **绝不批量杀 `javaw`**：服务端/客户端/用户的客户端都是 javaw。只用 PID 文件 + RCON（测试服）或窗口白名单（客户端）。
- `javaw` 是 `stop-client.mjs` 的白名单依据：标题以 `Minecraft` 开头。

## CI

`.github/workflows/ci.yml` 只跑无 jar 依赖的检查（JS 语法 / 插件侧测试 / 静态联动）；
`test-brain`、`test-astar`、`e2e` 需要本机 Minecraft jar，留在开发机跑。

## 文档地图

| 文档 | 内容 |
| --- | --- |
| `DIRECTION.md` | 用户判据（唯一） |
| `docs/THESIS.md` | 长期主张：MC 本质 / 三类知识 / 人味 / 沙盒=AGI 实验场正反两面 / 三种定位 |
| `docs/KNOWLEDGE.md` | 三类知识、L2 叫醒协议、`basis` |
| `docs/EVAL.md` | MC-HLE：专家情境题 + 盲评 |
| `docs/TRACE.md` | 策略语料 schema（待实现） |
| `docs/ARCHITECTURE.md` / `TESTING.md` / `TESTSERVER.md` / `PROTOCOL.md` | 架构 / 测试矩阵（三层）/ 测试服 / 契约 |
| `docs/KERNEL_BOUNDARY.md` | 内核/手/工具边界：DSH 只做身体，领域逻辑外置；改动足迹规则 |
| `docs/ALIGNMENT.md` | 四根柱子（地基/理解/学习/陪伴）+ HID 映射 + 颗粒度约定 |
| `docs/DSH/测试分层_261129.md` | 三层测试/世界快照/状态泄漏修复 |
| `docs/DSH/S模式_261202.md` | M6.1：自建服/本地存档 MVP（selfhost.mjs） |
| `docs/DSH/M6.2客户端桥_261202.md` | M6.2：客户端 mod + LittleSkin/Yggdrasil + 外部脑桥 |
| `docs/DSH/MLP与100bot_261203.md` | MLP 基本动作 + 100 bot 真实服仿真方向（PyTorch XPU 训练 / Java 身体） |
| `docs/DSH/嵌入mod_261203.md` | 运行时全嵌入 Java mod（Body/MLP/Swarm/Input/GUI）；Mineflayer 冻结 |
| `GOAL.md`（根目录） | 当前会话目标：plan + roadmap 的权威入口 |
| `docs/DSH/*_YYMMDD.md` | 每轮排查与思路记录 |
| `HANDOFF.md` | 交接 |

## LEGACY（代码在，勿参考）

`mc-player/`（旧 DSH 插件）、`brain2/`（旧 JS 决策）、`bridge/CommandExecutor`（客户端半边）、
`skills` 里提到 Baritone 的部分（当前未装）、`tests/`（旧插件测试，保留当回归）。
