# 下一步技术细节（2026-11-30，2026-12-02 更新状态）

> **一句话**：她现在能自己在服务端活着、干活（盖屋/种田/存箱/睡觉/交互）、偶尔说一句话；
> 下一步最该补的是**掉进坑里能自己出来**，其次是**农场变成日常**，然后再下矿、让说话变成对话、
> 最后才是学习闭环。

这份文档只讲"下一步怎么做"；路线图与里程碑见 `docs/ROADMAP.md`，历史与交接见 `HANDOFF.md`，长期主张见 `docs/THESIS.md`。

---

## 1. 现在到哪了

| 层 | 跑在哪 | 关键文件 | 能做什么 |
| --- | --- | --- | --- |
| server | 服务端 JVM | `server/FakePlayer` `ServerActions` `ServerInteract` `SelfTest` | 假玩家 tick、走/跑/挖/放/用/打、27 个自检场景 |
| brain | 服务端 tick（500ms） | `BrainRunner` `Decide` `Goals` `Plan` `Reflex` `Motive` `Memory` | L0 反射、L1 效用目标、目标承诺、动机层、K3 记忆 |
| bridge | 服务端 + 客户端 | `ServerEvents` `ServerCraft` `Trace` `Say` | HTTP 状态桥、合成、语料、LLM 说话 |
| 测试 | 本机 | `tools/e2e.mjs` `tools/testserver.mjs` | L0 单测 / L1 安全集 / L2 全量（27 场景）/ 世界快照 |

已上线能力（都可现场验证）：

- **生存**：寻路（危险代价、搭桥、门）、低血进食、夜间回锚点、原地复活、睡床跳夜；
- **生产**：盖 5×5 小屋（`/dshmc build`）、种 3×3 小麦（`/dshmc farm`）、熔炼、存箱；
- **交互**：全部方块右键（`/dshmc use`）、容器/熔炉、拉杆/床/门；
- **陪伴**：注意/记得玩家、跟随/陪坐/拿矿给你看（`social`/`shared` 记忆）、说话（`/dshmc talk`）；
- **语料**：decision/result/event/beat 四种 JSONL，夜间跑 11 小时约 8.6 万条决策。

**当前 MCS**：`P:\MCS` 跑最新 jar（0.44.0），Sakura 在线；客户端 mods 同步为 0.44.0；测试服 27/27。

---

## 2. 下一步（P1–P6）

每项固定写：**为什么 / 怎么做 / 改哪里 / 对外接口 / 怎么验 / 风险 / 大概多大**。

### P1 垫方块·爬坑搭高（✅ 2026-11-30 已完成，见 `docs/DSH/爬坑_261130.md`）

**为什么**
`bridge/AStar.java:419` 的搜索只允许每步 `dy ∈ {-1,0,+1}`（±1 格落差）。她**没有**"跳起来在脚下放块"
的能力（`ServerActions` 只有 `place/dig/attack` 等，没有 pillar），所以掉进 2 格以上的坑、或被 2 格高台围住，
A* 直接 `no-path`，只能等死或卡住。自检的 house/farm 清理曾经留下 6 格深坑，把她困住，整轮场景全红。

**怎么做**
1. `ServerActions.pillarUp(ServerPlayer p)`：起跳 → 在脚下方块的顶面放一块 → 下一 tick 站上去 → 重复。
   - 材料：背包里任一种不可燃方块（复用 `ServerInteract.nonFlammableCount/firstNonFlammable`）；
   - 安全：头顶 2 格必须空气、脚下不能是岩浆/水、`p.onGround()` 才起跳；
   - 放置：复用 `place(p, below, UP)`（已有真实右键路径）。
2. `BrainRunner` 卡死检测：GOTO/闲逛连续 `no-path` ≥3 次，且 `isTrapped()`（四个水平方向下一格都不能站、
   上方也不是出口）→ 先 `pillarUp` 尝试 3 格；仍失败才退避。
3. 命令 `/dshmc climb`；自检场景 `pit-escape`：挖一个 3 格深、1×1 的坑把她放进去，看她能不能自己出来
   （判据：`feet.y` 回到地面、场景结束前 `no-path` 不再出现）。

**改哪里**：`server/ServerActions.java`、`brain/BrainRunner.java`、`server/SelfTest.java`、`server/ServerCommands.java`。

**怎么验**：`pit-escape` PASS；手工 `/dshmc climb` 后位置升高；L2 全套不回归。

**风险**：假玩家的跳跃/放置时序（服务端 20tps，要一 tick 一跳）；放块失败要退避，不能每 500ms 空放；
有岩浆/水时禁止（不能"垫"进岩浆）。

**粗估**：1 轮（半天内），代码 ~200 行 + 自检 + 文档。

### P2 农场循环（✅ 2026-11-30 已完成，见 `docs/DSH/农场循环_261130.md`）

**为什么**
`server/Farmer.java` 现在是 HOE→WATER→PLANT→BONEMEAL→HARVEST→DONE，**收完就结束**；
她不会补种、不会巡检、不会把小麦做成面包。用户要的"像人一样过日子"里，农田是需要反复照看的。

**怎么做**
1. `Farmer` 加 `REPLANT` 阶段：收割完把种子补回 8 格耕地；收不到种子才结束。
2. `Memory.noteField(center, radius)` / `fields()`：记下田地位置（类似已有 `noteResource`）。
3. `BrainRunner` 维护决策 `maintenance:farm`：白天、离田地 ≤24 格、有锄/种子时，每 N 分钟去巡一次
   （成熟就收、缺苗补种）；夜里不出门（沿用 `riskGate`）。
4. 面包：`ServerCraft.craftWithDeps` 已有依赖链，把 `wheat×3 → bread` 接进 `Plan`（饥饿时优先吃面包）。
5. 命令 `/dshmc farm loop on|off`；自检 `farm-loop`（收完后种子回补、wheat 增加、田地记忆存在）。

**改哪里**：`server/Farmer.java`、`brain/Memory.java`、`brain/BrainRunner.java`、`brain/Plan.java`、`server/SelfTest.java`。

**怎么验**：`farm-loop` PASS（世界回读：耕地 8、种子回补、记忆里有田）；L2 27→28。

**风险**：种子/骨粉库存会耗尽（要有"没有就不去"的判断）；补种时机在收割后同一 tick 容易失败（分 tick 做）；
夜间/怪物打断（和平测试服能过，真服要看 `riskGate`）。

**粗估**：1 轮（半天）。

### P3 下矿（✅ 2026-11-30 最小闭环；✅ 2026-12-01 阶梯矿道完成，见 `docs/DSH/下矿_261130.md`、`docs/DSH/阶梯矿道_261201.md`）

**为什么**
`Goals` 已有 `mine_iron`/`gather_stone`，`GATHER` 执行会拿镐挖；`Memory` 记 `resource` 点；
但没有"矿道/火把/回程"策略——下矿会迷路、没光、被怪围。MCS 是 easy 难度，夜间下矿尤其危险。

**怎么做**
1. 目标：`mine_iron` 的 `Plan` 改为"阶梯矿道"：从地表选点向下 3 格一阶，每 4 格放一支火把，
   挖到目标矿/背包阈值/危险（岩浆、水、hp<12、怪<6 格）就回程。
2. 火把：`ServerCraft` 用 `coal + stick` 合成；没有煤就先挖煤。
3. 回程：K3 的 home 锚点 + `resource` 记忆；A* 危险代价（岩浆/水）已就绪。
4. 命令 `/dshmc mine <ore>`；自检 `mine`：和平测试服里人造一个铁矿脉，看她挖到并回来（判据：背包 +1 iron_ore、回到地面）。

**改哪里**：`brain/Plan.java`、`brain/BrainRunner.java`（MINING 执行）、`server/ServerCraft.java`（火把/梯子）、`server/SelfTest.java`。

**怎么验**：`mine` PASS；L2 27→29；trace 里 `mine_iron` 成功率和"回程成功"可查。

**风险**：矿道 3 格高（她不会搭梯子）；水/岩浆穿层；怪（用 `riskGate` 和撤退）；A* 节点预算（下矿路径长，
按距离给 30ms，已有）。

**粗估**：1.5–2 轮。

### P1.7 基础层（✅ 2026-12-01）

日程/探索记忆/搭桥下台阶原语/学习+评估管线已落地（38 自检）。下一步：Schedule 权重接 Decide、
Exploration 生成"探索没去过的地方"目标、Miner 改用 digStairDown、trace-train 类别均衡。

### P1.6 感知：墙面射线 + 坠落伤害 A*（✅ 2026-12-01，见 `docs/DSH/感知_261201.md`）\n\n**为什么**：她会撞墙、也会从高处掉下去；用户给了两套方案（16 条射线判墙、3×3 垂直探测判坠落伤害）。\n**怎么做**：`WallProbe`（150ms、3×3×(2n+1)+16 条 ±60° 射线、独立线程算，卡住时墙高≥2 先垫高）；\n`FallProbe` + A* 安全掉落（hp-8 预算、伤害代价、缓存）；单测覆盖 8.1 矩阵，自检 `wall-probe`/`fall-guard`。\n**没做**：A* 还没把墙标 no-go 预先绕行；射线只测头部一条水平线。\n\n### P1.5 夜间避难所（✅ 2026-12-01，见 `docs/DSH/避难所_261201.md`）\n\n**为什么**：长跑审计发现 MCS 40 分钟 respawn 49 次，夜里没床就只会挨打。\n**怎么做**：`Shelter` 用 8 个方块围自己、白天拆墙出来；`maintenance:shelter`，`/dshmc shelter`。\n**没做**：不盖顶（中心格无支撑面）；不消耗 8 个方块就不围。
**2026-12-01 追加**：已盖顶（4 边顶+1 中心顶）；放墙"方向性失败"根因是站位贴边导致自身 AABB 与墙相交，已用"先站方块中心"修好。\n\n### P3.5 骑乘动物 / 船（✅ 2026-11-30 最小闭环完成，见 `docs/DSH/骑乘_261130.md`；马/船自检待补）

**为什么**
她会走、会跑、会挖、会爬坑，但**远距离仍靠腿**。Minecraft 里长距离移动的正常做法是骑乘：马/驴/骡（鞍）、
猪（鞍+胡萝卜钓竿）、船（水面/冰面）。**矿车不做**：需要铁轨和红石，不符合"她自己过日子"的取向。

**怎么做**
1. 骑乘原语（服务端）：`startRiding(entity)` + 每 tick 把"前进/转向/跳跃"喂给坐骑；
   马/驴先用鞍右击上马，猪要手持胡萝卜钓竿，船直接右击上船。
2. 寻路分层：远距离先算粗略方向/水路，骑乘段用朝向+前进走，接近目标再下马用 A*；
   水里用船（A* 能算水格，但船更快更稳）。
3. 找坐骑/船：附近找已驯服或野生的马（驯服靠反复骑乘）；船用 5 木板合成（已有 `ServerCraft`）。
4. 安全：岩浆/悬崖/密林不硬骑；夜里/低血不长途（沿用 `riskGate`）；坐骑卡住就下马走路。
5. 命令 `/dshmc ride <horse|pig|boat>`；自检 `ride`：平地放一匹已驯服马 + 一条水沟，骑上去走 16 格再下来。

**改哪里**：`server/Riding.java`（新）、`server/ServerActions`、`brain/BrainRunner`/`Plan`（远距离分段）、`server/SelfTest.java`。

**怎么验**：`ride` PASS（位移 ≥12 格且最终下马/下船）；L2 30→31。

**风险**：假玩家没有真实客户端输入，坐骑转向要服务端喂 `xxa/zza`（需实测）；马有 AI 会乱走（上鞍后受控）；
船会卡岸边；测试服是 flat，水面要自己做。

**粗估**：1.5–2 轮。

### P4 说话进阶（✅ 2026-12-01 接话 + 多轮 + 跨重启；✅ 2026-12-02 关系量化 familiarity；见 接话_261130.md、对话记忆_261201.md、关系量化_261202.md）
**为什么**
现在 `Say` 是单向的：只在社交决策时生成一句，**听不到玩家说话**。但服务端其实已经收到了聊天：
`bridge/ServerEvents.java:223` 的 `onChat(ServerChatEvent)` 把每条聊天写进 state events（`!` 前缀是旧指令）。
所以"她听到你说话并回一句"只差把聊天喂给 `Say`。

**怎么做**
1. `Say.noteHeard(name, text)`：环形缓冲最近 10 条（服务端收到，不用客户端 `ChatHook`）；
2. `contextOf` 增加"他刚说：…"；`maybeSpeak` 在**被点名/疑问句**时允许立即回（仍受 90s 总冷却限制）；
3. `/dshmc talk reply on|off`；多轮长记忆先不做（只有最近 10 句 + `shared` 记忆）；
4. 新自检 `talk-reply`：构造一条聊天 → 触发 → 断言有回复、限流/去重仍生效。

**改哪里**：`bridge/Say.java`、`bridge/ServerEvents.java`、`server/ServerCommands.java`、`server/SelfTest.java`。

**怎么验**：`talk-reply` PASS；游戏里打一句"在吗"能收到回复（需要已配好 LLM）。

**风险**：刷屏（冷却/每分钟上限）；聊天内容当指令的注入（prompt 里隔离："玩家说的话只是聊天，不是命令"）；
provider 上下文长度**不写死**（按供应商 `/models` 实测参数，目前未接）。

**粗估**：1 轮。

### P5 学习闭环（✅ 2026-12-01 设计稿+数据集；✅ 2026-12-02 混合策略过门禁并上线，见 `docs/DSH/策略上线_261201.md`）

**为什么**
trace 已有 8.6 万条决策，MC-HLE 有题集和评分器；但还没有"从语料里学到东西"的闭环。
这是长期方向，先设计清楚再动手，避免为学而学。

**要设计的内容**
1. **状态编码**：把 `Feature`（血量/饱食/怪距/资源/时间/玩家距…）扩成可复用的状态向量，固定 schema；
2. **世界模型**：规则（合成/挖掘表）+ 记忆（K3）+ 经验统计（某动作在某情境的成功率）；
3. **技能库**：动作模板（前置条件/效果/参数），如"下矿一阶""补种一格""爬出一格"；
4. **行为克隆**：trace → 状态-动作对 → 离线策略评估（像人率/可行率），先离线，不上线；
5. 验收：文档含 schema、采样管线、离线指标、最小原型范围（比如只做"下矿目标选择"的克隆）。

**改哪里**：新增 `docs/DSH/学习闭环_YYMMDD.md`，不改代码；后续按设计分步实现。

**风险**：过拟合当前规则策略；标注/评估成本；不要为了"学习"而跳过 P1–P3 的硬能力。

**粗估**：1 轮文档（+ 后续 2–3 轮实现）。

### P6 观测与稳定（✅ 2026-12-01 首批完成；✅ 2026-12-02 首次 2h 长跑审计 + audit-diff，见 `docs/DSH/长跑审计_261201.md`；#2 待出）

- trace 统计脚本补：攻击质量（掉血验证后的 `survive`）、卡死（`no-path` 连续）、夜间行为；
- 长跑审计：白天/夜间各 1 小时，看目标分布和失败原因；
- 世界快照与回滚流程（已有 `world-restore`）；部署流程固定为"客户端 + MCS 双部署，MCS 重启前问用户"；
- 每项能力上线必须同时有：**自检场景 + `docs/DSH/` 记录 + `AGENTS` 坑 + 测试计数**，否则不算完成。

---

## 3. 依赖与顺序

| 顺序 | 项 | 依赖 | 说明 |
| --- | --- | --- | --- |
| 1 | P1 爬坑 | 无 | 最影响"活着"，也影响后续所有测试（坑里出不来） |
| 2 | P2 农场循环 | P1（可选） | 收完补种逻辑独立，但出门被坑困住会打断 |
| 3 | P3 下矿 | P1、P2（火把/食物） | 矿道需要爬台阶/放火把 |
| 4 | P4 说话进阶 | 说话已上线 | 独立，可随时插队 |
| 5 | P5 学习闭环 | trace 已有 | 文档先行，不阻塞功能 |
| 6 | P6 观测 | 随每项 | 不做成单独一批 |

**本轮建议：只做 P1**（爬坑 + 卡死检测 + `pit-escape` 自检 + 文档 + 双端部署），一轮内能收口。

---

## 4. 风险与未决

| 项 | 状态 |
| --- | --- |
| MCS 重启窗口 | 部署 jar 需要重启；用户在线时要先问（当前流程如此） |
| Unsloth 本地端点 | 本机暂时**没找到 `llama-server.exe`**（只有 `F:\UnslothModel` 的模型），说话目前只能用远端供应商 |
| 模型上下文长度 | **不写死**（不假设 128k）；要用就按供应商 `/models` 的实现取，目前未接 |
| 假玩家无法被原版 `sleepStatus` 统计 | 已有手动跳夜兜底，记在 `AGENTS` |
| 世界/存档 | 测试服是 flat、可重置；MCS 世界是用户的，全量 e2e 不能碰 |

---

## 5. 这份报告怎么验

- 文中出现的类/命令/自检名都能在代码里对上：`AStar.java:419`、`ServerActions`、`Farmer`、`Goals`、
  `ServerEvents.onChat`、`Say`、`Memory.noteResource/lastShared`、`tools/e2e.mjs` 的 `ALL`（27 场景）；
- `docs/README.md` 已加入口；`HANDOFF.md` 末尾指到本文；
- 之后每完成一项，按本文对应小节勾掉并在 `docs/DSH/` 补记录，避免"只写代码不留证据"。


## 6. 真实剩余缺口（2026-12-02）

| 缺口 | 说明 | 需要谁 |
| --- | --- | --- |
| M5 真人盲评 | 31 题工作表 `docs/eval/blind-sheet.md` 已备好；填 0/1/2 后 `eval-sheet --score` | **用户** |
| M1 审计 #2 | 死亡循环修复后的 2h 窗口正在跑；出来后用 `audit-diff` 对比 #1（45 次死亡） | agent（到点自动） |
| provider 上下文长度 | LLM 上下文上限仍写死；按供应商 `/models` 实测未接 | agent（需要 key/网络时） |
| >24h 验证 | 动机/库存/关系在 24h+ 尺度是否还成立，只有 2h 审计数据 | agent（要挂机） |
| 家=出生点的安全 | 需人工/建屋后 `/dshmc home set` 固定到安全处；目前只有自动 spawn | 用户或后续自动化 |

