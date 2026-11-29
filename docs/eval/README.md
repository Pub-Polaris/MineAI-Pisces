# MC-HLE 题集 v0（情境题 + 盲评）

> 规范见 [`docs/EVAL.md`](../EVAL.md)。这里放**真实语料采样出来的题目**，以及专家答案（草稿）。
> 题目不是编的：每条都能在 `P:\MCS\dshmc\trace\world/` 的语料里按 `snapshot.t` 找到原始决策。

## 文件

| 文件 | 内容 |
| --- | --- |
| `mc-hle-v0.jsonl` | 5 道题（机器生成骨架 + 人工专家答案草稿） |

每行字段：

```json
{
  "id": "mc-hle-0001",
  "situation": "夜里，hp=20/20，food=20/20，最近的怪 9.8 格，背包空，离家 21.4 格。",
  "snapshot": { "t": 1795927385884, "tick": 360, "pos": [227, 68, 89], "feature": { ... 28 维 ... } },
  "questions": [{"q":"next_action",...},{"q":"plan_5m",...},{"q":"why",...}],
  "current_behavior": {"goal":"survive","action":"ATTACK","basis":"motive","result":{"ok":false,"reason":"no-target"}},
  "expert_answer": {"next_action":"...","plan_5m":"...","why":"..."},
  "expert_status": "draft",
  "draft_verdict": {"current_behavior": 0, "scale": "2=像人 1=可行但机械 0=明显不对"},
  "tags": ["failure","night_far","empty_inv","motive"]
}
```

`expert_status`：`draft`（我写的，待用户复核）→ `reviewed`（用户确认）→ `frozen`（用于正式对比，不再改）。

## v0 的首批评分（草稿）

| 题 | 情境 | 当前行为 | 档位 | 主要问题 |
| --- | --- | --- | --- | --- |
| 0001 | 夜里、怪 9.8 格、空背包、离家 21 | `survive` / ATTACK | **0** | 近战够不着（>6 格），挥空 |
| 0002 | 夜里、无怪、离家 19.7 | `return_home` / GOTO | **2** | 正确：回家躲夜 |
| 0003 | 夜里、无怪、离家 16.8 | `gather_wood` / GATHER | **1** | 可行但机械：夜里露天砍树风险高，应先回家 |
| 0004 | 夜里、在家门口 1.6 格 | `return_home` / GOTO | **1** | 机械：已经到家还在"回家" |
| 0005 | 夜里、怪 29 格、在家门口 | `survive` / ATTACK | **0** | 29 格外的怪不构成威胁，主动接敌 |

**像人率（2 档）1/5 = 20%；可行率（≥1 档）3/5 = 60%。**
两个 0 档都指向同一个问题：**该不该打由"怪在不在 6 格内"决定，而不是由"它离我/离家多远"决定**。

## 怎么复核/扩充

1. 我按 `docs/EVAL.md` 的采样规则出题（`node tools/trace-sample.mjs`），写草稿答案；
2. 用户逐题改 `expert_answer` 并把 `expert_status` 改成 `reviewed`；
3. 定稿后 `frozen`，以后每个决策层版本跑同一套题，盲评对比；
4. 题量到 20–30 后，才谈"这一版比那一版更像人"的结论（见 EVAL.md §7 局限）。
