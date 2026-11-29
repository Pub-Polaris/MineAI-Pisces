# 策略语料（Trace）：schema v1

> 目的：把她"遇到什么 → 选了什么 → 结果如何 → 依据是什么"落成结构化数据，
> 供 `docs/EVAL.md` 的 MC-HLE 采样、`docs/KNOWLEDGE.md` 的知识调优、以及以后"编织长决策串"。
> 2026-11-29：schema v1 已实现（`bridge/Trace.java`、`tools/trace-stats.mjs`），自检场景 `trace`。

---

## 1. 开关与落盘

| 项 | 值 |
| --- | --- |
| 开关 | `-Ddshmc.trace=true`（默认关；MCS 的 `user_jvm_args.txt` 里打开） |
| 目录 | `<gameDir>/dshmc/trace/<worldName>/`（gitignored） |
| 分片 | `YYYYMMDD-HH.jsonl`（按小时；重启不覆盖） |
| 写入 | 有界队列（10k）+ 单后台线程，每 2s 或 200 行 flush；队列满丢弃并计数（写入 `beat.dropped`） |
| 线程纪律 | **绝不阻塞服务端 tick**；`nofreeze` 作为门禁（写盘时最大 tick 间隔仍 ≤200ms） |
| 体积预算 | ≈2 决策/秒 × 600 B ≈ 4–6 MB/小时；超过 7 天可删（后续加 gzip） |

---

## 2. 行格式：每行一个 JSON，`k` 区分类型，`v` 是 schema 版本（当前 `1`）

### 2.1 `decision`（每轮决策一行）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `k` | string | `"decision"` |
| `v` | int | `1` |
| `t` | int | epoch ms |
| `tick` | int | 服务端 tick |
| `pos` | [int,int,int] | 脚下方块坐标 |
| `hp` / `food` | number | 生存状态 |
| `goal` | string | 被选目标 |
| `reflex` | string\|null | 触发的反射（有则 `goal` 挂起） |
| `action` | string | 动作类型（GATHER/CRAFT/EAT/…） |
| `reason` | string | 动作参数/理由要点 |
| `switched` | bool | 是否换了主目标 |
| `scores` | object | 候选目标得分 Top5（`{goal: score}`） |
| `feature` | object | 28 维特征（`Feature.fields()` 的键） |
| `failed` | object | 失败计数（`{goal: n}`） |
| `basis` | string | `rule` \| `K1` \| `K2` \| `K3` \| `motive` \| `random` |
| `ref` | string\|null | 知识/记忆引用（知识条目 id、记忆 key） |

### 2.2 `result`（一次动作结束后一行）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `k` / `v` / `t` | | 同上 |
| `goal` / `action` | string | 对应决策 |
| `ok` | bool | 执行层返回值（**不等于目标达成**） |
| `reason` | string\|null | 失败原因（`no-path/no-target/no-animal/no-food/no-drop/dig-failed/craft-failed/...`） |
| `moved` | number | 本轮水平位移（格，看**世界变化**） |
| `arrived` | bool | 带坐标的动作（GOTO/回家）到没到目标 3 格内 |
| `tookMs` | int | 从决策到结果 |
| `delta` | object | `{pos:[x,y,z], inv:{item: +n}}` 世界变化（真相，不是返回值） |

### 2.3 `event`（关键事件，一行一个）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `k` / `v` / `t` | | 同上 |
| `type` | string | `death\|respawn\|hurt\|pickup\|craft\|smelt\|join\|leave\|blockBreak\|llm_call` |
| `data` | object | 事件相关字段（如 `{item:"oak_log",count:1}`、`{llm:"l2",tokens:800,ok:true}`） |

### 2.4 `beat`（心跳，每 10s 一行）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `k` / `v` / `t` | | 同上 |
| `pos` / `hp` / `food` | | 状态摘要 |
| `goal` | string | 当前目标 |
| `dropped` | int | 因队列满丢弃的行数（诊断用） |

---

## 3. `basis` 的含义（为什么这条最重要）

| 值 | 含义 | 来源 |
| --- | --- | --- |
| `rule` | 手写规则/反射/硬阈值 | 代码 |
| `K1` | 游戏规则知识（配方/燃料/硬度） | `RecipeManager` 等 |
| `K2` | 世界知识（LLM 提案/常识） | `docs/KNOWLEDGE.md` §2.2 |
| `K3` | 情境记忆（家/死亡点/资源点/episode） | `docs/KNOWLEDGE.md` §2.3 |
| `motive` | 动机层改写/否决（anchor/code/obsession） | `MotiveStore` + `Decide` |
| `random` | 探索（epsilon/novelty） | 代码 |

**用途**：`trace-stats` 能回答"她有多少决策真的用到了知识/记忆"，而不是全靠规则；
`EVAL.md` 的"知识调用率"指标也来自这里。

---

## 4. 统计口径（`tools/trace-stats.mjs` 要出的）

1. **目标分布**：每目标被选次数/总时长；
2. **动作成功率**：`result.ok / decision`，按目标分组；
3. **失败原因 Top**：`result.reason` 计数；
4. **情境→动作表**：按 `feature` 分桶（如 hp 区间 × 有无怪 × 昼夜）看选择一致率（→ 人味指标"偏好稳定"）；
5. **循环检测**：同一目标连续失败 ≥3 次、同一位置反复往返；
6. **连续性**：主目标切换率、平均保持时长；
7. **知识调用率**：`basis` 分布。

---

## 5. Episode 切分（"编织长决策串"的素材）

一个 episode 的边界（满足任一）：
- 主目标切换且新目标持续 ≥3 次决策；
- 关键事件（death/respawn/craft 完成/pickup 成功）；
- 空闲超过 10s（beat 里位置与目标都不变）；
- 玩家交互（join/chat）。

输出片段：`{episodeId, start, end, situation, actions[(goal,action,ok,reason,moved,arrived)], outcome, tags}`。

已实现：`node tools/trace-episodes.mjs --dir P:\MCS\dshmc\trace\world`（默认输出 `episodes.json`）。
这些片段就是以后 `Episodes.java` 检索的库。

---

## 6. 情境矩阵（主动造局面，不靠碰运气）

后续实验用固定脚本构造（MCS 上做，跑 2–3 分钟/格）：

| 维度 | 取值 |
| --- | --- |
| 血量 | 低（≤6）/ 正常 |
| 威胁 | 有怪贴脸 / 无怪 |
| 时间 | 白天 / 快入夜 |
| 遮蔽 | 有家 / 露天 |
| 资源 | 附近无树 / 有树；有镐 / 无镐 |
| 食物 | 空腹+有食物 / 空腹无食物 |
| 社会 | 无玩家 / 玩家靠近 |

每格跑完出一段 trace → 进 `docs/DSH/策略观察_*.md` 做对比。

---

## 7. 版本与迁移

- 字段增删 → `v` 升 `2`，`trace` 读取工具同时支持 v1/v2；
- 语义变更（例如 `basis` 增加枚举）也算升版；
- 删除字段要在本文档留"v1 → v2 迁移说明"。

## 8. 不做

- 不记逐 tick 位置（体积无意义）；
- 不记原始日志全文（用 `event` 摘要）；
- 不记玩家聊天内容原文（`event.data` 只记摘要/长度，隐私）。
