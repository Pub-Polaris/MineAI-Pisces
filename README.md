# MineAI-Pisces

一个**像真人的 Minecraft 玩家**：服务端假玩家 + 分层决策机，跑在自己的 NeoForge 1.21.1 专用服里。
不依赖客户端窗口、不抢你的键盘；有自己的家（anchor）、自己的规矩（code）、自己的执念（obsession），
并且把"为什么这么做"落成可统计的策略语料。

> 只用于**自己的世界 / 自己的专用服**。不要拿去公开服（自动化玩家在多数服务器属于作弊/违规）。

## 现在能做什么

| 能力 | 说明 |
| --- | --- |
| 服务端假玩家 | `ServerPlayer` 子类，自己驱动 tick；原版拾取/饥饿/回血/药水都正常工作 |
| L0 反射 | 掉虚空/溺水/岩浆/濒死/饿 → 最高优先，零延迟 |
| M0 动机层 | anchor（凭依对象/家）、code（个人法典）、obsession（荒谬执念）；**不进效用求和**，只做约束或否决 |
| L1 目标 | 15 个目标的效用选择（砍树/挖石/合成/进食/回家/生存/探索…） |
| L2 预留 | 只在"没见过/卡住"时叫醒 LLM（尚未接入） |
| 执行层 | A* 走路（12ms 预算）、挖/放/用/打、拾取状态机、最后 1~2 格精走 |
| 验证 | 10 个自检场景，一条命令在真机专用服上跑 PASS/FAIL |
| 语料 | JSONL：`decision/result/event/beat`，含 `basis`（rule/K1/K2/K3/motive/random）；`tools/trace-stats.mjs` 出统计 |
| 决策 | 夜间/低血门槛（不开始长途任务）、动机层（anchor/code/obsession）、目标效用 + 反射否决 |
| 交互 | `/dshmc` 全动作（走/挖/打/放/用/合成/跟随/聊天/容器/熔炉/状态/语料/动机）+ `POST /dshmc/server/command` 远程触发 |
| 评估 | `tools/trace-episodes.mjs` 切 episode；`tools/trace-sample.mjs` 从真实局面出 MC-HLE 情境题；v0 基线：像人率 20% / 可行率 60% |

## 架构

```
mc-mod/                     NeoForge mod（服务端）
  src/com/dshmc/server/     FakePlayer / ServerActions / SelfTest / 指令
  src/com/dshmc/brain/      Reflex / Goals / Decide / Plan / Pickup / Motive / Trace 接线
  src/com/dshmc/bridge/     服务端 HTTP 桥、权威合成、事件、Trace 记录器
tools/                      构建 / 部署 / 测试服 / e2e / trace 统计
docs/                       长期主张、知识、评估、语料 schema、每轮排查记录
tests/                      旧插件时代的纯 JS 测试（LEGACY，保留作回归）
mc-player/  brain2/         LEGACY：早期 DSH 插件 / JS 决策机，勿参考
```

## 快速开始

需要：JDK 21、Node.js、一个 NeoForge 1.21.1 专用服目录（或先装 headless 测试服）。

```bash
node tools/build-mod.mjs mc-mod            # 纯 javac 编译（零联网）
node tools/setup-testserver.mjs            # 可选：装一个 headless 测试服到 .data/testserver
node tools/e2e.mjs                         # 构建 → 部署 → 重启 → 10 个自检场景 → PASS/FAIL
node tools/e2e.mjs --dir 'P:\MCS' --keep   # 部署到自己的正式服并跑完不停服
```

运行需要的 JVM 参数（示例）：

```
-Ddshmc.autoSpawn=true -Ddshmc.brain=true -Ddshmc.fakeName=Sakura
```

语料开关：`config/dshmc.json` 里 `debug.trace=true`（或 `-Ddshmc.trace=true`）。

## 文档地图

先读这个顺序：

| 文档 | 内容 |
| --- | --- |
| [docs/THESIS.md](docs/THESIS.md) | 长期主张：MC 的本质、"人味"的可操作定义、HLE 式世界知识、沙盒作为 AI 实验场的正反两面 |
| [docs/KNOWLEDGE.md](docs/KNOWLEDGE.md) | 三类知识（规则 / 世界 / 情境）与 L2 叫醒协议 |
| [docs/EVAL.md](docs/EVAL.md) | MC-HLE：专家情境题 + 盲评，怎么判断"更像人" |
| [docs/TRACE.md](docs/TRACE.md) | 策略语料 schema v1 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) / [TESTING.md](docs/TESTING.md) | 分层与验证矩阵 |
| [HANDOFF.md](HANDOFF.md) | 交接：跑法、已验证、坑 |
| [AGENTS.md](AGENTS.md) | 机器事实与踩过的坑 |

## 状态与局限

- 已实机验证：在 MCS（NeoForge 1.21.1 专用服）上 63 个自检场景（默认跑 57 个快速场景，`--slow` 含烧炼/下矿/种田）（三层：离线门禁 / 安全集 / 全量）全 PASS（含熔炼闭环/容器/放置）；语料已能切 episode 并出 MC-HLE 题集；
  MCS 语料持续记录，`trace-stats` 可读。
- 未完成：SMELT（熔炉）、进食链路端到端、武器/护甲、episode 切分与 MC-HLE 题集、
  L2 知识接口、离线偏好学习/RL。
- 语料口径：`result.ok` 是"执行层返回值"，真正的世界变化看 `moved` / `arrived` / `delta`。

## License

MIT，见 [LICENSE](LICENSE)。
