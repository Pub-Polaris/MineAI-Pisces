# 测试与验证

> 一条原则：**判据看世界真相**（背包、位置、方块、tick 间隔），不看返回值、不看"没有报错"。
> 每次改完先跑门禁，再按需跑一个自检场景；不要为了看一眼就重启客户端等几分钟。

## 1. 离线门禁（几秒，改完必跑）

| 命令 | 覆盖 | 失败时看 |
| --- | --- | --- |
| `node tests/run-all.mjs` | 插件侧 6 套（accounts / decide / goals / launch-config / plan / reflex） | 对应 `tests/*.test.mjs` 断言 |
| `node tools/test-brain.mjs` | Java brain：Plan / Goals / Decide+Reflex（纯函数） | `javac` 输出 / 断言行 |
| `node tools/test-astar.mjs` | A*：可站判定、目标高度、远目标、**预算回归** | `AStarTest` 断言 |
| `node tools/check-linkage.mjs` | 联动 6+2 项：版本、配置键、词汇表唯一、动作契约、上行字段、import 环、`SELFTEST` marker、测试服 JVM 参数 | 报错行会给「A 改了 B 没改」 |

## 2. 自检场景（自动，分钟级）

都在 **headless 测试服**里跑（`docs/TESTSERVER.md`），不需要客户端、不需要渲染。

```bash
node tools/e2e.mjs --scenario pickup,walk,astar-budget,nofreeze,craft-chain,flee
```

| 场景 | 做什么 | PASS 判据 |
| --- | --- | --- |
| `pickup` | 假玩家脚边放一块 `oak_log` → 挖 → 等 `ItemEntity` → 走拾取状态机 | 背包对应物品 +1，且 `item.isRemoved()` |
| `walk` | `walkTo` 8 格外平坦落点 | 8s 内水平位移 ≥6 格 |
| `astar-budget` | 构造被墙隔开的不可达目标跑 `findAirPath` | `timedOut` 或耗时 ≤60ms |
| `nofreeze` | 10s 窗口统计服务端 tick 间隔 | 最大间隔 ≤200ms 且没有 `Can't keep up` |
| `craft-chain` | 给 3 个原木，走 `ServerCraft.craftWithDeps("crafting_table")` | 背包里 `crafting_table` 数量 +1（原木→木板→工作台） |
| `flee` | 脚边放一只僵尸，走 L0 的 `ServerActions.fleeFrom` | 5s 内水平位移 ≥3 格（跑开），僵尸收掉 |
| `respawn` | 把假玩家打死，等 BrainRunner 的复活逻辑 | 8s 内 `!isDeadOrDying()` 且 hp>0 |
| `explore` | 走 `BrainRunner.exploreFor`（附近没资源时走出去找） | 12s 内位移 ≥5 格 |
| `motives` | 设 home 锚点（20 格外+夜间）、加 forbid、加执念，走一次 `Decide.decide` | `basis=motive & goal=return_home`；forbid 被否决；执念被 pin；存盘重载还在；跑完恢复原文件/时间 |
| `trace` | 强制开 trace，写 decision/beat/event，停写排空后读文件 | 文件含 decision≥1、beat≥1、rows≥3，`nofreeze` 不回退 |
| `smelt` | 放熔炉+1 原矿+1 煤，走 `Smelt` 状态机 | ≤30s 背包 `iron_ingot` +1（实测 10.4s） |
| `chest` | 放箱子 → `deposit` 2 → `withdraw` 1 | 数量守恒、箱内剩 1 |
| `place` | 给 1 圆石，换手 → 找依附面 → 放 | 世界方块真的变化 |
| `store` | 放箱子 + 塞 3 组圆石，走 `storeSurplus` | 可存 ≥100、实际存入 >0、圆石只剩 16 |
| `run` | 长距离 walkTo，观察是否冲刺 | 8s 内出现过 sprint（`sawSprint`，场景开始时 `resetSprintStats`） |
| `freelook` | 边走边看 3.5s | pitch 变化 ≥1° 且位移 >1.5 |
| `bridge` | 造 2×21 岩浆壕沟，给 16 圆石，让她走到对岸 | 位移 >2.5 且真的铺了桥（跑完恢复空气） |
| `lowhp-eat` | hp=8、food=17、给 3 个面包，调 `eatNow` | 25s 内 food≥19 或 hp 上升（实测 1.6s） |
| `memory` | 记死亡点/容器/资源点 → 存盘 → 重载 | 三类记忆都在、`nearestContainer`/`lastDeath` 查得到；跑完还原文件 |

输出契约（`docs/PROTOCOL.md` 有完整定义）：

```
[SELFTEST] <name> PASS key=value...
[SELFTEST] <name> FAIL reason=...
[SELFTEST] DONE pass=N fail=M
```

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
| `%TEMP%\dshmc-bridge.log` | mod 自己的日志（客户端/服务端共用） |
| `%TEMP%\dshmc-client.log` | 客户端 stdout/stderr（人工回归时用） |
| `.data/failures/<时间戳>/` | `e2e` 失败时自动保存的关键日志片段 |

## 5. 失败处理约定

- 任何一步失败：保留日志到 `.data/failures/`，在对应 `docs/DSH/*.md` 写清失败点与下一步。
- 不为了"跑通"放宽判据；判据错了就改判据并在文档里写原因。

## 已知 flake

- 测试服是真实生存世界：mob 可能打断自检。观察过一次 espawn FAIL reason=no-fake-player（被史莱姆连续打死），单独重跑通过。
- 正式服（MCS）跑自检前确认她不在战斗中；motives 会临时改动机文件并在结束时恢复。
