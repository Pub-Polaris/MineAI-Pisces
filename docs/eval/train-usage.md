# trace-train 用法（情境 → 动作分类器）

`tools/trace-train.mjs`：把策略语料（[`docs/TRACE.md`](../TRACE.md)）训练成单步分类器，
用**按时间切分**的验证集对照"多数类基线"，回答"规则/数据里有多少可学的信号"。
零第三方依赖（只用 `node:fs` / `node:path`）。

## 命令

```bash
# 只统计、不写盘（默认）
node tools/trace-train.mjs --dir P:\MCS\dshmc\trace\world --json

# 写 <目录>/metrics.json
node tools/trace-train.mjs --dir P:\MCS\dshmc\trace\world --json --out .data\train-run-1

# fixture 自测（临时目录，CI 可跑）
node tools/test-trace-train.mjs
```

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--dir <目录>` | `<仓库>/.data/trace` | 递归读 `.jsonl` |
| `--split <0~1>` | `0.8` | 前段训练、后段验证的比例 |
| `--epochs <N>` | `200` | SGD 轮数 |
| `--lr <x>` | `0.05` | 学习率 |
| `--seed <N>` | `42` | 每轮洗牌种子（固定复现） |
| `--json` | 关 | stdout 只输出 JSON |
| `--out <目录>` | 关 | 写 `metrics.json`；**默认不写盘** |

退出码：`0` 正常；`1` 没有可用样本 / 切分后某一侧为空；`2` 参数或目录错误。

## 口径

- **配对**：`decision`（有 `feature`）→ 之后第一条同日标、同动作的 `result`，与 `trace-dataset.mjs` 完全一致；
  不匹配的计入 `unpaired`。标签 = 配对样本的 `action`，缺失回退 `goal`。
- **特征**：`feature` 里的**数值键**（布尔/字符串不参与），缺失补 `0`；
  用训练集 min/max 归一化到 0..1，验证集超范围截断；训练集内恒定的特征丢弃（归一化后恒 0，权重不更新）。
- **切分**：按 `t` 升序排序后，前 `--split` 训练、其余验证。**绝不随机切**：
  trace 每 500ms 一条决策，相邻样本高度相关，随机切会把同一段 episode 同时放进两侧，准确率虚高。
- **类别**：取训练集出现最多的 ≤10 个标签，其余样本排除并计数（`excludedSamples`）。

## 模型

多项逻辑回归：softmax + 逐样本 SGD，偏置项一并学习；`seed=42` 固定每轮洗牌顺序。

## 指标

| 字段 | 含义 |
| --- | --- |
| `baseline.valAccuracy` | 训练集最多标签（`baseline.label`）在验证集上的准确率 |
| `model.valAccuracy` / `model.trainAccuracy` | 模型验证/训练准确率 |
| `perLabel` | 每类 `{total, correct, accuracy}`；验证集无样本时 `accuracy=null` |
| `samples` / `used` / `train` / `val` | 配对样本、入模型样本、训练、验证数 |
| `features` / `featureKeys` / `constantFeatures` | 可变特征数 / 全部数值键 / 丢弃的常量键 |
| `classes` / `classCount` | 进入模型的标签（≤10） |
| `time` | `trainMax` / `valMin` / `valMinGteTrainMax`（为 `true` 才算无时间泄漏） |

## 实测（2026-12-01，`P:\MCS\dshmc\trace\world`）

```text
13 文件 · 332789 行（坏行 0）
配对样本 97541（unpaired 105251）→ top10 类排除 122 → 训练 77910 / 验证 19509
24 个数值特征全部可变；10 类：WANDER GATHER FLEE ATTACK GOTO FOLLOW_PLAYER SMELT HUNT CRAFT EAT
baseline（WANDER） 99.46% ；模型 99.77%（训练集 90.95%）
时间切分：trainMax=1796118038318 < valMin=1796118038868（无泄漏）
200 epochs/lr=0.05/seed=42，训练约 8.5s
```

**怎么读这组数**：验证集 19509 条里 19403 条是 `WANDER`，所以 99.77% 基本在测"多数类"，
不代表模型会区分动作（`ATTACK` 4.17%、`GOTO` 0%）。时间切分是为了防泄漏，这组语料的后 20%
恰好是长时间闲逛期；要评估"情境 → 动作"的区分力，得用类别更均衡的时段或按类分层（未实现）。
语料仍在实时增长，同一命令在不同时刻跑出的样本数会略有差异。

fixture 自测 `node tools/test-trace-train.mjs`：36 项断言（合成 `food<10 → EAT` 可分语料，
覆盖配对/切分/特征口径/baseline/model/分组/`--split`/`--out`/无数据退出码），全部通过。


## 上线门禁（M4）

```bash
node tools/trace-train.mjs --dir P:\MCS\dshmc\trace\world --json --fail-if-worse
# 退出码：0 允许上线；3 模型验证准确率低于规则基线（goal→动作 多数映射）
```

规则基线口径：训练集里每个 goal 的多数 action 作为预测（当前决策机就是 goal→action 的规则表），
验证集按自己的 goal 预测。M4 要求"模型不劣于规则"才允许上线。

当前语料实测：rule 99.72% vs model 99.14% → **不允许上线**（验证集几乎全是 WANDER，模型主要在学多数类；
需要类别均衡/分层后再评）。


## 宏指标与类别加权（2026-12-01）

- 新增 `macroF1` / 每类 precision/recall / `balancedAccuracy`（类别极不均衡时比 accuracy 有意义）；
- 新增 `--class-weighted`：按训练集类别频率反比加权（上限 5），让模型更关注少数类；
- **M4 门禁改看 macroF1**（`--fail-if-worse`），不再用被多数类主导的 accuracy。

当前语料（110k 配对样本，时间切分 80/20）：

| 指标 | 规则（goal→动作） | 模型 | 模型（class-weighted） |
| --- | --- | --- | --- |
| 验证准确率 | 99.7% | 99.0% | 85.8% |
| macroF1 | **75.2%** | 45.2% | 44.9% |
| 平衡准确率 | 79.5% | 44.3% | 57.3% |

结论：类别加权把平衡准确率从 44.3% 拉到 57.3%，但 macroF1 仍远低于规则基线 → **继续不上线**。
下一步：按目标/时段分层采样，或把 goal 本身作为特征喂给模型。


## 导出策略（2026-12-01）

```bash
node tools/trace-train.mjs --dir P:\MCS\dshmc\trace\world --policy-out .data/policy.json
```

导出 `{v, featureKeys, mins, maxs, classes, weights(扁平), dims, metrics, gate}`：
- 权重按 softmax 线性层展开（含偏置），特征顺序 = featureKeys；
- 归一化用训练集 mins/maxs（超出截到 0..1）；
- 带本次 metrics 与 gate 结果，便于"离线重放/上线评估"对照；
- `--json` 时提示走 stderr，stdout 保持纯 JSON。


## 按目标诊断（2026-12-01 追加，116.9k 样本）

`trace-train` 现在输出 `perGoal`：每个验证集 goal 上"模型准确率 / 规则准确率 / 差"。
当前验证集（时间切分 20%）：

| goal | 样本 | 模型 | 规则 | 差 |
| --- | --- | --- | --- | --- |
| get_food | 107 | 0.0% | 100.0% | -100.0pp |
| return_home | 152 | 11.2% | 100.0% | -88.8pp |
| shelter | 277 | 13.7% | 86.3% | -72.6pp |
| gather_wood | 164 | 0.0% | 70.1% | -70.1pp |
| idle | 20,998 | 99.2% | 99.1% | +0.1pp |
| survive | 763 | 74.3% | 48.9% | **+25.4pp** |

结论：模型不是"全面更差"，而是**在少数类上塌掉**（get_food/return_home/gather_wood 全 0），
在 survive 上反而比规则强 25pp —— 但整体 macroF1 仍 36.6% vs 规则 60.9%，门禁继续拒绝上线。
下一步（M4）：按目标分层采样/加权 + 允许"仅 survive 用模型"的混合策略（需单独门禁）。


## 目标加权实验（2026-12-01，同一份 116.9k 语料）

新增 `--goal-weighted`：按训练集 **goal 频率反比**加权（上限 5），直接针对 perGoal 里少数目标塌掉的问题。

| 配置 | 准确率 | macroF1 | 平衡准确率 | get_food | return_home | gather_wood | survive |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 规则（goal→动作） | 97.0% | **60.9%** | 64.3% | 100% | 100% | 70.1% | 48.9% |
| 模型（默认） | 95.5% | 36.6% | 36.3% | 0% | 11.2% | 0% | **74.3%** |
| 模型 + goal 加权 | 93.8% | 43.5% | 45.9% | 15.9% | 29.6% | - | **74.3%** |
| 模型 + goal + class 加权 | 25.3% | 35.4% | 56.9% | 6.5% | 52.6% | 62.8% | - |

结论：
- goal 加权把 macroF1 从 36.6% 拉到 43.5%，少数目标从"全 0"变成 16~30%，但仍远低于规则 60.9%；
- 两种加权叠加会把整体准确率打到 25%（少数目标涨、多数塌），**不是可上线配置**；
- **模型唯一稳定赢规则的是 survive（+25pp）** —— 这支持"混合门禁"而不是"整体替换规则"。


## 专职策略实验：--filter-goals（2026-12-01）

```bash
node tools/trace-train.mjs --dir P:\MCS\dshmc\trace\world --filter-goals survive
```

只保留某些 goal 的样本再训练（例如只学 survive）。实测（当前 11.9 万样本 → 9,887 survive 样本）：

| 策略 | 准确率 | macroF1 |
| --- | --- | --- |
| 规则 | 46.0% | 15.8% |
| 模型（只学 survive） | **73.5%** | **41.1%** |

结论：和全量训练出来的 survive 表现（74.3%）基本相同——**数据量不是瓶颈，特征/标签噪声才是**；
所以线上继续用全量模型 + 混合门禁（survive 用模型），不需要单独训一个 survive 专用模型。


## 重训记录（2026-12-02，修复后新语料）

- 语料：**122,895** 配对样本（比上次 +5,993，含死亡循环修复后的行为）；
- 规则：96.3% / macroF1 **62.6%**；模型：92.9% / macroF1 32.8%；
- **混合（survive 用模型）：96.4% / macroF1 69.1% —— 仍通过门禁**；
- 但 `survive` 上模型优势从 +25pp 降到 **+0.7%**（规则自身修好了：不硬打、先撤），
  说明"规则变强 → 模型可接管的优势变小"；当前仍保留旧 policy.json，等审计 #2 后再决定换不换。
- 新导出策略临时文件：`.data/policy-261202.json`（未部署）。
