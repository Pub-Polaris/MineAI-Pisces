# 契约：mod ↔ 工具/插件

> 改任何一边之前先看这里；`tools/check-linkage.mjs` 会自动检查其中可检查的部分。

## 1. 自检 marker（mod → 日志 → e2e）

`server/SelfTest.java` 输出，`tools/e2e.mjs` 解析：

```
[SELFTEST] 开始：pickup,walk,astar-budget,nofreeze（4 个场景）
[SELFTEST] ▶ pickup
[SELFTEST] <name> PASS key=value...
[SELFTEST] <name> FAIL reason=...
[SELFTEST] DONE pass=N fail=M
```

| 约定 | 值 |
| --- | --- |
| 前缀 | `[SELFTEST] `（注意方括号与空格，e2e 用 `includes` 精确匹配） |
| 场景名 | `pickup` / `walk` / `astar-budget` / `nofreeze` / `craft-chain` / `flee` / `respawn` / `explore` / `motives` / `trace` / `smelt` / `chest` / `place` / `store` / `memory` / `lowhp-eat` / `bridge` / `run` / `freelook` / `use` / `sleep` / `door-walk` / `companion` / `together` / `house` / `farm` / `farm-loop` / `mine` / `ride` / `talk` / `talk-reply` / `shelter` / `wall-probe` / `fall-guard` / `daily-plan` / `bridge-ahead` / `stair-mine` / `explore-unknown` / `mine-down` / `tidy` / `talk-memory` / `talk-persist` / `motive-24h` / `yard` / `drown-escape` / `home-stock` / `home-anchor` / `ride-boat` / `home-light` / `craft-sword` / `stats` / `auto-build` / `phantom-shelter` / `respawn-safe` / `wander-unstick` / `death-recover` / `torch-around` / `combat-pacing` / `combat-kite` / `armor-equip` / `bed-craft` / `sleep-night` / `cook-meat` / `camp-repair` / `torch-player` / `follow-assist` / `mood-state` / `creeper-fuse` / `base-camp` / `policy-hybrid` / `pit-escape` |
| 结束标记 | `[SELFTEST] DONE pass=` —— e2e 只等这一行 |
| 触发 | `/dshmc selftest <逗号分隔>` 或 `-Ddshmc.selftest=<...>`（启动后 3 秒） |
| 日志位置 | 测试服 `.data/testserver/logs/console.log` |

新增场景时必须同步：`SelfTest` 的 `case`、`docs/TESTING.md` 的表格、`tools/e2e.mjs` 的默认列表。
`check-linkage.mjs` 会检查前两者一致。

## 2. 服务端 HTTP 桥（DSH/脚本拉）

监听 `127.0.0.1:18766`（`-Ddshmc.serverPort` 可改），仅在 `Config.ACTIVE` 时启动。

| 端点 | 返回 |
| --- | --- |
| `GET /dshmc/server/state` | 服务端权威状态快照（玩家位置/血量/饥饿/时间/事件游标） |
| `GET /dshmc/server/events?since=N` | `seq > N` 的原生事件（chat / blockBreak / damage / join / leave） |
| `POST /dshmc/server/command` | 触发任意 `/dshmc` 交互：body 为 `{"cmd":"say 你好"}` 或纯文本（见 `docs/DSH/交互工具_261129.md`） |

## 3. 客户端桥（LEGACY，已停用）

> ⚠️ 这一节描述的是旧架构（客户端 mod 驱动本地玩家、DSH 下发命令）。
> 当前架构是**服务端假玩家**，不需要它；仅在手动 `-Ddshmc.clientBot=true` 做人工旁观时才有意义。
> 代码仍在 `bridge/BridgeClient`，标 LEGACY，勿基于它继续开发。

旧的"客户端推、DSH 回命令"：mod 每 200ms POST 状态到 `-Ddshmc.bridge.url`（默认
`http://127.0.0.1:18765/dshmc/state`），响应里可带回 `commands[]`。

- **每条结果必须带 `id`**：少了它 DSH 会丢弃回复，表现为"客户端 N 秒内没有回报"。
- 默认关闭：假玩家在服务端以后，客户端半边只剩副作用（每 tick 扫世界、驱动本地玩家、抢按键）。

## 4. RCON（测试服）

只绑 `127.0.0.1:25675`，密码在 `.data/testserver/rcon.txt`。
`tools/testserver.mjs console "<命令>"` 用它发指令（不带前导 `/`）。

## 5. system property

| 属性 | 作用 | 谁设置 |
| --- | --- | --- |
| `dshmc.clientBot` | 客户端半边总开关 | `launch-client.mjs --client-bot` |
| `dshmc.autoSpawn` | 进世界生成假玩家（= 服务端半边 ACTIVE） | 测试服 `user_jvm_args.txt` |
| `dshmc.fakeName` / `dshmc.skinFrom` | 假玩家名字 / 皮肤来源 | 同上 |
| `dshmc.brain` | 开决策机 | `--brain` / 测试服 |
| `dshmc.dumpDecisions` | 每次决策打一行 | 同上 |
| `dshmc.keepRunning` | 单人世界失焦不暂停 | `launch-client.mjs` |
| `dshmc.selftest` | 启动后自动跑自检 | 临时 |
| `dshmc.serverPort` | 服务端 HTTP 端口（默认 18766） | 可选 |

## 6. 配置文件

`<gameDir>/config/dshmc.json`（`config/UserConfig.java`，游戏内 F9 可改）：

```json
{
  "bridge":   { "url": "...", "intervalMs": 200 },
  "brain":    { "enabled": false, "owner": "ingame", "tickMs": 500, "failLimit": 6, "failCooldownMs": 20000 },
  "behavior": { "digRadius": 32, "reach": 4.0, "allowDigBelow": 1, "sprint": true,
                "autoRespawn": true, "selfDefense": true, "narrate": true },
  "debug":    { "logLevel": "normal", "logGiveUp": true, "dumpDecisions": false }
}
```

## 7. `/dshmc` 指令

```
spawn [名字] | despawn | who
goto <x y z> | mine <方块> | attack | stop
selftest pickup,walk,astar-budget,nofreeze
```
