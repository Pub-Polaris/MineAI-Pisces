# 学习闭环（P5 设计稿 + 最小落地）

> 2026-12-01。目标不是"再写一堆规则"，而是让她的行为**从自己跑出来的语料里改进**。
> 本文是设计稿；本批已经落地的是**可复现的数据集与统计**（`tools/trace-dataset.mjs` + `tools/trace-stats.mjs`），
> 训练/上线留给后续，先保证数据与评估口径是对的。

---

## 1. 现在有什么

| 料 | 内容 | 规模（MCS 语料实测） |
| --- | --- | --- |
| trace JSONL | decision / result / event / beat 四类行 | 12 个分片、201,224 行 |
| decision.feature | 29 个状态特征（hp/food/怪距/资源/工具/夜/光照/玩家距/家距/空闲时长/失败表） | 每条决策都有 |
| result | ok / reason / moved / arrived / tookMs | 和决策配对后 48,787 个样本 |
| 样本 ok 率 | 动作是否返回成功 | 66.8%（32,588 ok / 16,199 fail） |
| 夜里样本 | `feature.isNight` | 21,329 |

样本导出：

```bash
node tools/trace-dataset.mjs --dir P:\MCS\dshmc\trace\world --out .data/dataset.jsonl
node tools/trace-stats.mjs   --dir P:\MCS\dshmc\trace\world
node tools/test-trace-stats.mjs    # fixture 自走，CI 可跑
```

每行样本：`{t, state(feature), goal, action, rule, basis, night, result{ok,reason,moved,arrived,tookMs}}`。

**已知口径问题**（不藏）：

- 决策每 500ms 一条，result 只在动作结束时出 → 81,177 条决策没有配对结果（单步样本只覆盖"动作结束"那部分）；
- `ok` 只代表动作函数返回成功，不等于"这一步做得对"；
- 语料是规则策略跑出来的，直接克隆会把规则的毛病一起学走。

## 2. 四块设计

### 2.1 状态编码

- 第一版直接复用 `feature` 的 29 个键（全部数值/布尔/短字符串），做归一化（hp/20、food/20、距离 log 缩放）；
- 字符串特征（below/playerName）先做 one-hot 或丢弃；
- schema 固定版本号，`Trace` 加字段时 dataset 同步升版，旧样本可降级使用。

### 2.2 世界模型（三小层，先做查表）

1. **规则**：合成/挖掘表（`ServerCraft`、`ServerActions` 已有），用于校验候选动作可行性；
2. **记忆**：K3（death/container/resource/field）——"哪儿有矿/田/箱子"；
3. **经验统计**：按（goal, 状态桶）统计动作成功率/平均位移——先做 `trace-stats` 的按目标/按昼夜分组，不做复杂模型。

### 2.3 技能库

把现在的动作升级成"带前置/效果"的技能模板：

| 技能 | 前置 | 效果 | 现状 |
| --- | --- | --- | --- |
| 爬坑 | 有方块、头顶空 | +1 格高度 | ✅ P1 |
| 下矿一段 | 有镐、有光 | 矿 +1 | ✅ P3（MVP） |
| 农场一轮 | 田、种子、锄 | 小麦 +，补种 | ✅ P2 |
| 骑一段 | 坐骑/船 | 位移 | ✅ P3.5 |
| 追踪玩家 | 玩家可见 | 距离缩小 | ✅ 陪伴 |
| （待做）建阶梯矿道 | 镐+火把 | 到指定深度 | ❌ |

后续"学"的目标之一就是**给技能库补模板**（从语料里发现"某情境下重复出现的动作序列"）。

### 2.4 行为克隆（离线，先不上线）

1. 数据集按**时间切分**：前 80% 训练、后 20% 验证（不随机切，避免同一段连续决策泄漏）；
2. 模型第一版用简单分类器（Node 里实现多项逻辑回归/决策树即可，不引入大依赖），预测 `action`（或 `goal`）；
3. 指标：
   - 验证集动作命中率（对照规则策略的实际动作）；
   - 按目标分组的命中率（防止只学会 idle）；
   - **MC-HLE 像人率**（`tools/mc-hle-score.mjs`）不下降；
   - 可行性：预测的动作在状态里前置满足的比例。
4. 上线规则：离线命中率显著高于"总是选最高频动作"的基线、且 MC-HLE 不降，才允许作为**建议**喂给决策层（先不直接接管）。

## 3. 本批最小落地（已完成）

- `tools/trace-dataset.mjs`：语料 → 单步样本 JSONL + 统计（动作/目标/ok率/夜里样本/特征覆盖）；
- `tools/trace-stats.mjs`：新增攻击质量、卡死 streak、昼夜失败率、每目标 Top3 失败原因、`--json`；
- `tools/test-trace-stats.mjs`：fixture 自测 18 项断言（CI 可跑）。

## 4. 验收（下一批）

| 项 | 判据 |
| --- | --- |
| 数据集可复现 | 同一语料两次导出，行数/ok 率一致 |
| 切分无泄漏 | 训练/验证按时间切，验证集不包含训练时间段的决策 |
| 基线 | "最高频动作"基线的验证命中率算出来（当前动作分布：idle/WANDER 占绝对多数） |
| 模型 | 简单分类器验证命中率 > 基线，且按目标分组不塌 |
| 安全 | 只做建议，不直接接管；离线失败不影响游戏 |

## 5. 风险 / 不做

- **标签噪声**：`ok` 不等于好决策；
- **分布偏**：idle/WANDER 占大头（26,470 / 48,787），模型可能只会 WANDER；
- **规则策略的毛病被克隆**：先用"与规则不一致但更优"的案例做误差分析，不盲目模仿；
- **不做**：在线 RL、微调 LLM、用学习层替换规则层（在离线证据不足前）；
- 上下文/模型参数按 provider 实测再谈（不假设长度）。


---

## 训练器落地与 M4 门禁（2026-12-01）

- 工具：`tools/trace-train.mjs`（时间切分 + 数值特征归一 + softmax/SGD；36→38 条 fixture 断言）。
- **规则基线**：训练集 goal → 多数 action（当前决策机就是 goal→action 规则表），验证集按 goal 预测。
- **上线门禁**：`--fail-if-worse`，模型验证准确率低于规则基线时退出码 3。
- 当前语料（106,529 配对样本，时间切分 80/20）：
  - majority baseline 98.58%
  - **规则 baseline 99.72%**
  - 模型 99.14%
  - 结论：**模型暂不达标，不上线**；原因之一是验证集 ~99% 是 WANDER（多数类），
    下一步要先做类别均衡/分层评估，再谈让模型参与决策。


## 均衡评估（2026-12-01 追加）

trace-train 增加宏指标（macroF1 / 平衡准确率 / 每类 precision,recall）与 --class-weighted，
M4 门禁从 accuracy 改为 **macroF1**（accuracy 被 WANDER 主导，没有意义）。当前：
规则 75.2% macroF1 vs 模型 45.2%（类别加权后 44.9%，平衡准确率 57.3%）。
→ 仍不达标。下一步：分层采样 / 把 goal 作为特征喂给模型，再比。

- 策略导出：`--policy-out <file>` 写出特征/归一化/权重/指标（供离线重放与上线评估）；fixture 断言权重维度自洽。


## 按目标诊断（2026-12-01）

trace-train 增加 perGoal（每个 goal 的模型/规则准确率与差）：
模型在 survive 上 +25.4pp，但 get_food / return_home / gather_wood 为 0%（少数类塌掉），
整体 macroF1 36.6% < 规则 60.9% → 不上线；下一步做按目标分层采样与"仅 survive 用模型"的混合门禁。


## 目标加权实验（2026-12-01）

--goal-weighted：macroF1 36.6% → 43.5%，少数目标从 0% 升到 16~30%，仍 < 规则 60.9%；
goal+class 双加权打到准确率 25%，不可上线。模型唯一稳定优势是 survive（+25pp）→ 下一步混合门禁。


## 混合门禁（2026-12-01）

--hybrid-goals survive：规则 + 仅 survive 用模型 → 准确率 97.9%、macroF1 73.4%（规则 60.9%），
门禁通过（hybridAllowed=true）。下一步：服务端 PolicyRuntime 加载导出策略，只接管 survive 决策，失败回退规则。


## 重训（2026-12-02）

修复后语料 122,895：规则 macroF1 62.6%，混合（survive 用模型）69.1% —— 门禁仍通过；
但 survive 优势降到 +0.7%（规则自身变强）。policy.json 暂不替换，等审计 #2。
