# 测试与验证

> 一条原则：**判据看世界真相**（背包、位置、方块、tick 间隔），不看返回值、不看"没有报错"。
> 第二原则：**日常玩不跑全量**。全量会改世界、会重启，只用于改完执行层之后的验证，且只在
> `.data/testserver` 跑；真服默认只跑安全集。

## 0. 三层测试（先选层，再选命令）

| 层 | 何时跑 | 命令 | 会改世界吗 | 会重启吗 |
| --- | --- | --- | --- | --- |
| **L0 离线门禁** | 每次改完代码 | `test-brain` / `test-astar` / `run-all` / `check-linkage` | 否 | 否 |
| **L1 安全回归** | 日常、改完小东西、想确认她还活着 | `e2e --quick`（测试服）或 `e2e --quick --no-restart --yes`（运行中的服） | 否 | 测试服会；`--no-restart` 不会 |
| **L2 全量** | 改了执行层/交互/新场景后 | `e2e`（默认 testserver；全 73 场景，默认 67） | **是**（放箱/岩浆壕沟/挖块/塞物品） | 是 |

真服（`P:\MCS`）规则：

- **任何** e2e 操作都必须显式 `--yes`，否则直接拒绝（防止误停用户的服）；
- 只允许 L1 安全集（`--quick --yes`）；L2 全量还要 `--allow-world-changes --yes`，且跑前自动快照；
- 先看计划不动作：`node tools/e2e.mjs --dry-run --quick --dir P:\MCS --yes`。

## 1. L0 离线门禁（几秒，改完必跑）

| 命令 | 覆盖 | 失败时看 |
| --- | --- | --- |
| `node tests/run-all.mjs` | 插件侧 6 套（accounts / decide / goals / launch-config / plan / reflex） | 对应 `tests/*.test.mjs` 断言 |
| `node tools/test-brain.mjs` | Java brain：Plan / Goals / Decide+Reflex / Motive / Look（纯函数） | `javac` 输出 / 断言行 |
| `node tools/test-astar.mjs` | A*：可站判定、目标高度、远目标、危险代价、搭桥、**预算回归** | `AStarTest` 断言 |
| `node tools/check-linkage.mjs` | 联动项：版本、配置键、词汇表唯一、动作契约、上行字段、import 环、`SELFTEST` marker、测试服 JVM 参数 | 报错行会给「A 改了 B 没改」 |
| `node tools/test-mcp.mjs` | MCP 冒烟（需要服在跑；initialize/tools/list/status/say） | HTTP/JSON-RPC 响应 |
| `node tools/test-trace-train.mjs` | trace-train 合成语料（36 项） | 时间切分/model>baseline 断言 |
| `node tools/test-eval-run.mjs` | eval-run fixture（78 项） | `eval-run: 78 passed` |
| `node tools/test-talk-stats.mjs` | talk-stats fixture（7 项） | `talk-stats: 7 passed` |
| `node tools/test-eval-sheet.mjs` | eval-sheet fixture（11 项） | `eval-sheet: 11 passed` |
| `node tools/test-longrun-report.mjs` | longrun-report fixture（10 项） | `longrun-report: 10 passed` |
| `node tools/test-audit-diff.mjs` | audit-diff fixture（9 项） | `audit-diff: 9 passed` |

## 2. 自检场景（73 个）

```bash
node tools/e2e.mjs --quick --fresh   # 建议：干净测试世界（--fresh 删 testworld 重建）                                  # L1：8 个安全场景，默认 testserver
node tools/e2e.mjs --quick --fresh   # 建议：干净测试世界（--fresh 删 testworld 重建） --no-restart --yes --dir P:\MCS   # L1：不重启，直接对运行中的服发
node tools/e2e.mjs                                          # L2：默认 67 个（跳过 smelt/mine/stair-mine/mine-down/farm/farm-loop）—— 实测约 200s；--slow 跑全部 73 个。
# 已部署好的服务器上迭代单场景：--fast --scenario <名>（不构建/不重启，约 2s/场景）
node tools/e2e.mjs --fast --scenario pickup
node tools/e2e.mjs --scenario pickup,walk                   # 只跑指定场景
```

安全集（`--quick`）：`walk, astar-budget, nofreeze, trace, run, freelook, motives, memory` ——
只走路/只读文件或改完会还原，**不动世界方块**。

| 场景 | 做什么 | PASS 判据 |
| --- | --- | --- |
| `pickup` | 脚边放 `oak_log` → 挖 → 等 `ItemEntity` → 走拾取状态机 | 背包对应物品 +1，且 `item.isRemoved()` |
| `walk` | `walkTo` 8 格外落点 | 10s 内水平位移 ≥5.5 格（地形卡住 5.9 也算走过） |
| `astar-budget` | 被墙隔开的不可达目标跑 `findAirPath` | `timedOut` 或耗时 ≤60ms |
| `nofreeze` | 10s 窗口统计服务端 tick 间隔 | 最大间隔 ≤200ms 且没有 `Can't keep up` |
| `craft-chain` | 给 3 个原木，走 `ServerCraft.craftWithDeps("crafting_table")` | 背包 `crafting_table` +1（原木→木板→工作台） |
| `flee` | 脚边放僵尸，走 L0 `fleeFrom` | 10s 内水平位移 ≥3 格，僵尸收掉 |
| `respawn` | 把假玩家打死，等 BrainRunner 复活 | 8s 内 `!isDeadOrDying()` 且 hp>0 |
| `explore` | 走 `BrainRunner.exploreFor` | 12s 内位移 ≥5 格 |
| `motives` | home 锚点放到 40 格外+夜间，加 forbid、执念，走一次 `Decide.decide` | `basis=motive & goal=return_home`；forbid 被否决；执念被 pin；存盘重载还在；跑完恢复文件/时间 |
| `trace` | 强制开 trace，写 decision/beat/event，停写排空后读文件 | 含 decision≥1、beat≥1、rows≥3，`nofreeze` 不回退 |
| `smelt` | 直接给熔炉装料（1 原矿+1 煤，不依赖背包空位） | ≤30s 取到 `iron_ingot +1` |
| `chest` | 放箱子 → `deposit` 2 → `withdraw` 1 | 数量守恒、箱内剩 1 |
| `place` | 给 1 圆石，换手 → 找依附面 → 放 | 世界方块真的变化 |
| `store` | 放箱子 + 塞 3 组圆石，走 `storeSurplus` | 可存 ≥100、实际存入 >0、圆石只剩 16 |
| `run` | 长距离 walkTo，观察是否冲刺 | 8s 内出现过 sprint（`sawSprint`；场景开始 `resetSprintStats`） |
| `freelook` | 边走边看 3.5s | pitch 变化 ≥1° 且位移 >1.5 |
| `bridge` | 造 2×21 岩浆壕沟，给 16 圆石，走到对岸 | 位移 >2.5 且真的铺了桥（跑完恢复空气） |
| `lowhp-eat` | hp=8、food=17、给 3 个面包 | 25s 内 food≥19 或 hp 上升 |
| `together` | shared 记忆写入/重载 + `decideTogether` 跟随/陪坐/分享/正事优先 | `shared/follow/sit/show/busy` 全 1，跑完清测试数据 |
| `farm` | 3×3 土台+给锄头/种子/骨粉/水桶 → `Farmer` 跑完 | 8 耕地+中心水+8 株+收割≥1，小麦进背包；跑完清土台 |
| `house` | 清 5×5 工地+给木板/门 → `HouseBuilder` 跑完 | 世界里 55 块木板 + 1 门，跑完清工地并恢复动机 |
| `ride` | 24 格路 + 带鞍猪 + 胡萝卜钓竿 → 骑 16 格 | 位移 ≥12 且最终下坐骑 |
| `mine` | 3×3 石台+走道+3 铁矿，给石镐/煤/木棍 → 挖完回起点 | `mined≥2`、`raw_iron` 增加≥2、回到起点 ≤10 格 |
| `farm-loop` | 3×3 田一轮（含补种）+ 田地记忆 | 耕地还在、补种后地上有作物、收割≥1、`field=1` |
| `pit-escape` | 2 格深坑 + 16 圆石 → 她自己垫出来 | `escaped=1`（feet 回到地面）；跑完填回地面 |
| `tidy` | 脚边箱子 + 3 组圆石 + 石镐 → `Tidy` 整理 | moved>0、圆石剩 16、箱子非空、镐还在 |
| `mine-down` | 脚下 4 格埋 1 铁矿 → Miner 挖台阶下去 | 60s 内 mined≥1 |
| `explore-unknown` | 平地起点调 `exploreUnknown`，朝最近未访问区块走 | 30s 内位移 ≥8 且新增 ≥1 条路标 |
| `daily-plan` | 固定 dayTime 断言 Schedule（纯函数，不碰世界） | 时段/目标槽/权重/户外安全全对 |
| `bridge-ahead` | 4 格宽 4 格深缺口 + 16 圆石 → 逐格站到缺口边沿调 `bridgeAhead` | placed=4、桥面 4 格都是实心方块 |
| `stair-mine` | 平地逐格站到台阶边沿调 `digStairBlock`×4 | steps=4、dug=4、hp 不掉 |
| `wall-probe` | 正前 4 格砌 5 宽 3 高石墙 → 探针采样 | 正面命中 ≥5、墙高 ≥2 |
| `fall-guard` | 抬到 10 格高台，测同列落点伤害/预算 | fall=10 damage=7；hp10 无安全落点、hp20 有 |
| `shelter` | 平地 + 24 圆石 + 夜里 → 启动避难所（测试短等待） | 8 面墙都放出来（built≥7），状态机正常收工 |
| `death-recover` | 设 8 格死亡点 → `recoverIfNeeded` | goal=recover、rule=maintenance:recover |
| `wander-unstick` | 3 格深坑 + 8 圆石 → `tryWanderUnstick` | 30s 内 y 至少上升 1 格 |
| `respawn-safe` | 调 `findSafeSpot(p,40)` | 落点存在、脚/头都是空气 |
| `respawn-safe-loop` | 连续死亡判定（120s 内第 2 次） | 2 次真、1 次假、过期假 |
| `night-shelter` | 夜间安全纯判据：床/有顶/挖壁龛/4 格掩体/分段返航 | plan/fallback/legTarget/coverOffsets 全对 |
| `phantom-guard` | 世界真相：见天识别、有顶位置、挖壁龛/平地掩体 | hasRoof/findCoveredSpot/findDigSpot 判定正确，跑完恢复 |
| `wander-no-target` | 连续选不出 WANDER 目标 | 第 1 次只计数、第 2 次开始自救 |
| `stats` | 调 `Stats.summary(p)` | 含 hp/food/pos/home/policy/shelter 等字段 |
| `craft-sword` | 给 4 圆石 + 2 木棍 → 合成石剑 | made≥1、数量增加、能拿在手上 |
| `combat-kite` | 纯判据：进度 0.3/距离 2 格/近战怪 | true；冷却满/远/非怪 false |
| `armor-equip` | 铁四件 + 钻石头盔 | 先穿 4 件、再只换头盔 |
| `bed-craft` | 3 羊毛 + 3 木板 → `craftWithDeps("bed")` | 产出 ≥1、床数 +1 |
| `creeper-fuse` | 纯判据：膨胀状态/距离² | 3 格内必撤、>10 格安全、膨胀后 7~10 格仍撤 |
| `follow-assist` | 纯判据：玩家被怪打/距离/血量 | 该帮=true、太远/没威胁/她太残=false |
| `mood-state` | 受伤×2 / 玩家靠近×6 / 死亡 / 衰减 | 害怕→开心→害怕→平静 |
| `cook-meat` | 熔炉 + 生牛肉 + 煤 → Smelt | 熟牛肉 +2 |
| `camp-repair` | 摆过基地 + 拆掉设施 | repairNeeded=true、补材料后可修 |
| `torch-player` | 夜里单点 `placeTorchAt` | 方块变火把、方块光≥1 |
| `sleep-night` | dayTime 6000→18000 + 放床 | 白天不睡、夜里要睡 |
| `combat-pacing` | 铁剑+铁斧，重置冷却 | 剑优先、冷却未满返回 wait、冷却好后命中掉血 |
| `base-camp` | 2 箱+熔炉+工作台+床+篝火 | placed≥4、箱子≥2、熔炉/工作台各≥1 |
| `torch-around` | 玩家周围 `startAround` + 12 火把 | placed≥6、地面火把≥6 |
| `home-light` | 平地 + 8 火把 + home → 点灯状态机 | placed≥2 且世界火把≥2 |
| `ride-boat` | 24 格水面 + 船 → 骑上开 12 格 | 移动 ≥8 格且下船 |
| `home-anchor` | setHome → save → reload | 坐标读回一致 |
| `policy-hybrid` | 手写 policy → load → predict（hp=5/20/停用） | EAT / IDLE / null |
| `home-stock` | 放箱子塞 5 面包 + 32 圆石 → `stockSummary` | bread=5、cobblestone=32 |
| `drown-escape` | 水下一格 + 头顶冰块 → 反复 `swimUp` | 头格不再是水（真正出来），≤15s |
| `yard` | 7×7 平地 + 64 圆石 → `YardBuilder` 围 5×5 围墙 | 墙块 ≥28、南门洞 2 格仍空、placed ≥28 |
| `motive-24h` | 执念 adoptedAt 改成 24h 前 → 存盘/重载 → 动机层评估 | 仍保留且 evaluate 返回 gather_wood |
| `talk-persist` | 两轮对话 → `saveMemory` → reset → `loadMemory` | 读回成功、对话含第一句、轮数 ≥1、familiarity ≥2 |
| `talk-memory` | 注入 transport 记录 prompt；两轮"被点名"对话 | 第二次 prompt 含第一句内容、轮数 ≥2 |
| `talk-reply` | 注入 transport：模拟被点名/闲聊/开关关闭 | 被点名回一句、闲聊不回、关闭后不回 |
| `talk` | 注入 transport：completions/responses 解析 + 去重 + 冷却 | `l1` 短句、重复/连续被抑制、responses 能说；不联网/不改世界 |
| `companion` | social 记忆写入/重载 + `Social.decide` 四种情形 | `remembered/near/busy/reunion` 全 1，跑完清测试数据 |
| `use` | 放贴地拉杆+木门 → 右键交互 | 拉杆 `powered=1`、门 `open=1` |
| `sleep` | 摆床+调到夜里 → `sleepInBed` → 等早晨 | 5s 内跳夜（原版不跳则手动推进） |
| `door-walk` | 墙+门挡路 → `walkTo` 对岸 | 穿过去且门是开着的 |
| `memory` | 记死亡点/容器/资源点 → 存盘 → 重载 | 三类记忆都在、最近容器/死亡点查得到；跑完还原文件 |

输出契约（`docs/PROTOCOL.md`）：

```
[SELFTEST] <name> PASS key=value...
[SELFTEST] <name> FAIL reason=...
[SELFTEST] DONE pass=N fail=M
```

## 2.1 世界快照与回滚（L2 专用）

- L2 跑之前会自动执行：**停服 → 复制 `<dir>/world` → `.data/world-backups/<目录名>-<时间>/`**，
  默认保留最近 5 份（`--keep-backups N` 可调）；
- 列出：`node tools/world-restore.mjs --list`
- 回滚：`node tools/world-restore.mjs --restore <快照名> --dir P:\MCS --yes`
  （会停服；当前世界改名 `world.pre-restore-<时间>` 保留，不删）。

## 3. 人工回归（只在最后做一次）

```bash
node tools/deploy-mod.mjs
node tools/launch-client.mjs --username Sakura --world 新的世界 \
     --bat "F:\SAK\1.21.1-NeoForge_21.1.267.bat" --brain
```

看 3 件事：她自己在做事（`决策 act` 持续）、`[GATHER] ... after > before`、客户端日志没有
`Can't keep up`。看完用 `node tools/stop-client.mjs --wait 15000` 收掉。

## 4. 日志位置

| 日志 | 内容 |
| --- | --- |
| `.data/testserver/logs/console.log` | 测试服 stdout/stderr（含 mod 的 `[dshmc]` 行） |
| `P:\MCS\logs\console.log` | 正式服控制台 |
| `%TEMP%\dshmc-bridge.log` | mod 自己的日志（客户端/服务端共用） |
| `%TEMP%\dshmc-client.log` | 客户端 stdout/stderr（人工回归时用） |
| `.data/failures/<时间戳>-*/` | `e2e` 失败时自动保存的关键日志片段 |

## 5. 失败处理约定

- 任何一步失败：保留日志到 `.data/failures/`，在对应 `docs/DSH/*.md` 写清失败点与下一步。
- 不为了"跑通"放宽判据；判据错了就改判据并在文档里写原因。
- 自检场景之间会互相影响（前一个场景的路径/方块/背包）→ 每个场景开始必须 `stop()` 清残留；
  给物品不要依赖背包空位（满了会静默失败），直接给方块实体或先清位。

## 已知 flake

- 测试服是真实生存世界：mob 可能打断自检。观察过一次 `respawn FAIL reason=no-fake-player`（被史莱姆连续打死），单独重跑通过。
- 正式服（MCS）跑自检前确认她不在战斗中；motives 会临时改动机文件并在结束时恢复。
