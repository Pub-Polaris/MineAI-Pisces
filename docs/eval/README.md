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
---

## v1（2026-11-29，修复后语料）

- 采样：`node tools/trace-sample.mjs --dir P:\MCS\dshmc\trace\world --last-min 40 --n 10 --out docs/eval/mc-hle-v1.jsonl`
- 10 题：4×低血夜逃、2×夜里采集、2×craft_tools、2×idle；答案草稿已填（`expert_status=draft`）。
- 基线（我的草稿档位）：

| 指标 | v0 | v1 |
| --- | --- | --- |
| 像人率（2 档） | 20% | **60%** |
| 可行率（≥1 档） | 60% | **100%** |
| 明显不对（0 档） | 2 题 | **0 题** |

- v1 里"怪在近战外仍 ATTACK"的 0 档样例消失，因为 `survive` 已加近战门控；
- v1 仍有 4 题判 1 档（机械）：夜里空背包仍去采集、白天满包闲逛、出门不先存箱 —— 下一个决策层改进目标。
---

## v2（2026-11-29，A1/A2/K3 之后）

- 采样：`node tools/trace-sample.mjs --dir P:\MCS\dshmc\trace\world --last-min 45 --n 10 --out docs/eval/mc-hle-v2.jsonl`
- 9 题（去重后），9 题都有草稿答案。
- 基线：像人率 **44%**（4/9）、可行率 100%、0 档 0。
- **不能直接和 v1 的 60% 比**：v2 题面被"hp 2.7 持续数分钟"的低血局面主导（9 题里 5 题低血）。
- 已确认修好：夜里出门 → `risk_gate` 回家 / `shelter` 待着（这些题 v2 判 2 档）。
- 新暴露：**低血 + 背包 27 个食物却不吃**（5 道 1 档全是这个原因）→ 下一件 A4 低血进食。
---

## v3（2026-11-29，A4 / 寻路危险代价之后）

- 采样：`node tools/trace-sample.mjs --dir P:\MCS\dshmc\trace\world --last-min 12 --n 10 --out docs/eval/mc-hle-v3.jsonl`
- 7 题（去重后），均有草稿答案。
- 基线：像人率 **71%**（5/7）、可行率 100%、0 档 0。
- 关键变化：`hp=9.7/food=17` 的低血夜里局面，决策变成 `low_hp_eat -> EAT`（v2 里同局面判 1 档）。
- 剩余 2 道 1 档都是**执行失败**（smelt 失败、附近没树的 gather 失败），不是"决策不该做"。