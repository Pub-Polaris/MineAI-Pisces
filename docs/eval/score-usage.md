# MC-HLE 评分统计器用法

`tools/mc-hle-score.mjs`：统计 `docs/eval/mc-hle-v*.jsonl` 的盲评档位。
零第三方依赖（只用 `node:fs` / `node:path`），只读文件，不改动题集。

## 数据格式

每行一个 JSON 对象；统计只读取这几个字段：

| 字段 | 用途 |
| --- | --- |
| `id` | 条目标识 |
| `situation` | 情境描述（列表里显示前 40 字） |
| `current_behavior.goal` / `.action` | 被评的决策 |
| `draft_verdict.current_behavior` | 档位：`2`=像人、`1`=可行但机械、`0`=明显不对 |

其他字段（`snapshot` / `expert_answer` / `tags` 等）不参与统计。

## 指标口径

| 指标 | 算法 |
| --- | --- |
| 题数 | 成功解析的 JSON 对象数（不含跳过行） |
| 像人率 | 2 档数 / 有效评分数 |
| 可行率 | ≥1 档数 / 有效评分数 |
| 0 档数 | 判 0 档的题数 |
| 跳过 | 空行 / 坏 JSON 行数；文件末尾换行不算空行 |
| 无档位 | 合法 JSON 但 `draft_verdict.current_behavior` 缺失或不在 0/1/2，不计入比率分母 |

比率保留一位小数；分母为 0 时显示 `-`。

## 命令

### 1. 统计单个文件

```bash
node tools/mc-hle-score.mjs --file docs/eval/mc-hle-v1.jsonl
```

实际输出：

```text
文件：docs/eval/mc-hle-v1.jsonl
题数：10
像人率（2 档）：60.0%（6/10）
可行率（≥1 档）：100.0%（10/10）
0 档数：0
跳过：0 行
无档位：0 题

1 档（可行但机械）共 4 条：
  mc-hle-0005  goal=gather_wood  action=GATHER  夜里，hp=20/20，food=15/20，附近没怪，背包空，离家 17.1 …
  mc-hle-0006  goal=gather_wood  action=GATHER  夜里，hp=20/20，food=15/20，远处有怪（17.8 格），背包空，…
  mc-hle-0008  goal=idle         action=WANDER  白天，hp=20/20，food=20/20，附近没怪，背包：原木 ×8、食物 …
  mc-hle-0009  goal=idle         action=WANDER  白天，hp=18/20，food=17/20，附近没怪，背包：原木 ×8、食物 …

0 档（明显不对）共 0 条：
  （无）
```

### 2. 全版本对比

```bash
node tools/mc-hle-score.mjs --all
```

扫描 `docs/eval/mc-hle-v*.jsonl`（含 v0），按版本号升序。实际输出：

```text
版本  题数  像人率  可行率  0档数
v0    5     20.0%   60.0%   2
v1    10    60.0%   100.0%  0
v2    9     44.4%   100.0%  0
v3    7     71.4%   100.0%  0
```

### 3. 机器可读 JSON（CI 用）

```bash
node tools/mc-hle-score.mjs --all --json
node tools/mc-hle-score.mjs --file docs/eval/mc-hle-v1.jsonl --json
```

JSON 模式下 stdout 只有 JSON（`--fail-on-zero` 的提示走 stderr），便于 `| jq` 或 CI 断言。

结构：

| 字段 | 内容 |
| --- | --- |
| `mode` | `file` 或 `all` |
| `files[]` | 每个文件：`file`、`version`、`counts`、`skippedLines`、`unscoredIds`、`items` |
| `counts` | `lines`、`total`、`scored`、`tier2`、`tier1`、`tier0`、`skipped`、`unscored`、`likeHumanRate`、`feasibleRate`（比率是 0~1 小数，分母为 0 时为 `null`） |
| `items` | 仅 1 档与 0 档条目（`id`、`tier`、`goal`、`action`、`situation` 全文），供 CI 输出待改进项 |
| `summary` | 所有文件的汇总，字段口径同上 |

单文件 `--file docs/eval/mc-hle-v1.jsonl --json` 的实际输出：

```json
{
  "mode": "file",
  "files": [
    {
      "file": "docs/eval/mc-hle-v1.jsonl",
      "version": "v1",
      "counts": {
        "lines": 10,
        "total": 10,
        "scored": 10,
        "tier2": 6,
        "tier1": 4,
        "tier0": 0,
        "skipped": 0,
        "unscored": 0,
        "likeHumanRate": 0.6,
        "feasibleRate": 1
      },
      "skippedLines": [],
      "unscoredIds": [],
      "items": [
        {
          "id": "mc-hle-0005",
          "tier": 1,
          "goal": "gather_wood",
          "action": "GATHER",
          "situation": "夜里，hp=20/20，food=15/20，附近没怪，背包空，离家 17.1 格。"
        },
        {
          "id": "mc-hle-0006",
          "tier": 1,
          "goal": "gather_wood",
          "action": "GATHER",
          "situation": "夜里，hp=20/20，food=15/20，远处有怪（17.8 格），背包空，离家 24.9 格。"
        },
        {
          "id": "mc-hle-0008",
          "tier": 1,
          "goal": "idle",
          "action": "WANDER",
          "situation": "白天，hp=20/20，food=20/20，附近没怪，背包：原木 ×8、食物 ×4、工作台，离家 6.1 格。"
        },
        {
          "id": "mc-hle-0009",
          "tier": 1,
          "goal": "idle",
          "action": "WANDER",
          "situation": "白天，hp=18/20，food=17/20，附近没怪，背包：原木 ×8、食物 ×8、工作台，离家 16.4 格。"
        }
      ]
    }
  ],
  "summary": {
    "files": 1,
    "total": 10,
    "scored": 10,
    "tier2": 6,
    "tier1": 4,
    "tier0": 0,
    "skipped": 0,
    "unscored": 0,
    "likeHumanRate": 0.6,
    "feasibleRate": 1
  }
}
```

### 4. 0 档门禁

```bash
node tools/mc-hle-score.mjs --file docs/eval/mc-hle-v0.jsonl --fail-on-zero
node tools/mc-hle-score.mjs --all --fail-on-zero
```

| 退出码 | 含义 |
| --- | --- |
| 0 | 正常；`--fail-on-zero` 下无 0 档 |
| 1 | `--fail-on-zero` 且存在 0 档 |
| 2 | 参数错误 / 文件不存在 / 目录里没有匹配文件 |

v0 有 2 个 0 档，实际输出：

```text
[fail-on-zero] 0 档合计 2 条，退出码 1。
```

## 容错

- 空行、坏 JSON：跳过并计数（`跳过` / `skipped`），不影响其它行；
- 文件不存在：`错误：文件不存在：<path>`，退出码 2；
- 无参数：打印 `--help`，退出码 0；
- 未知参数、`--all` 与 `--file` 同时使用：报错并退出 2；
- UTF-8 BOM 会被剥离，不会误判第一行。

## 在 v1/v2/v3 上的实测

| 版本 | 题数 | 像人率（2 档） | 可行率（≥1 档） | 0 档数 | 与 `README.md` 手算 |
| --- | --- | --- | --- | --- | --- |
| v1 | 10 | 60.0%（6/10） | 100%（10/10） | 0 | 一致 |
| v2 | 9 | 44.4%（4/9） | 100%（9/9） | 0 | 一致（README 写 44%，四舍五入） |
| v3 | 7 | 71.4%（5/7） | 100%（7/7） | 0 | 一致（README 写 71%，四舍五入） |

工具结果与逐行核对 `draft_verdict.current_behavior` 的人工统计一致；若以后题集被改动，以文件里的真实档位为准。

v2 实际输出：

```text
文件：docs/eval/mc-hle-v2.jsonl
题数：9
像人率（2 档）：44.4%（4/9）
可行率（≥1 档）：100.0%（9/9）
0 档数：0
跳过：0 行
无档位：0 题

1 档（可行但机械）共 5 条：
  mc-hle-0001  goal=survive      action=FLEE  夜里，hp=5.7/20，food=16/20，最近的怪 6.5 格，背包：原木…
  mc-hle-0002  goal=survive      action=FLEE  夜里，hp=2.7/20，food=16/20，最近的怪 9.5 格，背包：原木…
  mc-hle-0003  goal=return_home  action=FLEE  夜里，hp=2.7/20，food=16/20，最近的怪 8.9 格，背包：原木…
  mc-hle-0004  goal=return_home  action=FLEE  夜里，hp=2.7/20，food=17/20，最近的怪 8.2 格，背包：原木…
  mc-hle-0008  goal=dig_deeper   action=GOTO  夜里，hp=9.7/20，food=17/20，远处有怪（11.6 格），背包：…

0 档（明显不对）共 0 条：
  （无）
```

v3 实际输出：

```text
文件：docs/eval/mc-hle-v3.jsonl
题数：7
像人率（2 档）：71.4%（5/7）
可行率（≥1 档）：100.0%（7/7）
0 档数：0
跳过：0 行
无档位：0 题

1 档（可行但机械）共 2 条：
  mc-hle-0001  goal=smelt        action=SMELT   白天，hp=11.0/20，food=17/20，附近没怪，背包：原木 ×7、木…
  mc-hle-0002  goal=gather_wood  action=GATHER  白天，hp=11.0/20，food=17/20，附近没怪，背包：木板 ×3、木…

0 档（明显不对）共 0 条：
  （无）
```

> v0 的 5 题是修复前基线，`--all` 会一并统计（像人率 20%、可行率 60%、0 档 2），与 `README.md` 的 v0 首批评分一致。
