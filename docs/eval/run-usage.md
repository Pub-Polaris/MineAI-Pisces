# MC-HLE 评估运行器用法

`tools/eval-run.mjs`：一条命令统计 `docs/eval/mc-hle-v*.jsonl` 的盲评档位，可选校验数据、写报告。
统计口径**复用** `tools/mc-hle-score.mjs`（指标定义见 [`score-usage.md`](score-usage.md)）；零第三方依赖，只读题集。

## 命令

| 命令 | 作用 |
| --- | --- |
| `node tools/eval-run.mjs` | 统计默认目录（`docs/eval`），打印汇总与分版本表 |
| `node tools/eval-run.mjs --check` | 逐行校验 `v*.jsonl`；坏行/无文件报错退出 1 |
| `node tools/eval-run.mjs --check --json` | 同上，输出机器可读 JSON（CI 用） |
| `node tools/eval-run.mjs --json` | 统计结果以 JSON 输出 |
| `node tools/eval-run.mjs --write` | 写 `report-<yyyymmdd-HHmm>.md` 与 `.json` 到 `--out` 目录 |
| `node tools/eval-run.mjs --dir <目录>` | 换 eval 目录（测试 fixture 用） |
| `node tools/eval-run.mjs --out <目录>` | 换报告输出目录（不存在会自动创建） |

`--check` 与 `--write` 同时给时，先校验，有坏行就不写报告。

## 参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--dir <dir>` | `docs/eval` | eval 目录，只认 `mc-hle-v<数字>.jsonl` |
| `--out <dir>` | `docs/eval` | 报告输出目录，仅 `--write` 用 |
| `--check` | 关 | 只校验，不统计、不写文件 |
| `--write` | 关 | 统计并写 `.md` / `.json` 报告 |
| `--json` | 关 | stdout 只输出 JSON |
| `-h` / `--help` | 关 | 打印帮助 |

## 校验口径（--check）

每行必须有契约里的 `id / goal / action / score`，落盘字段对应：

| 契约字段 | 实际字段 |
| --- | --- |
| `id` | `id`（非空字符串） |
| `goal` | `current_behavior.goal`（非空字符串） |
| `action` | `current_behavior.action`（非空字符串；`null` 允许，表示反射/原地无动作，如 `shelter`） |
| `score` | `draft_verdict.current_behavior`（`0` / `1` / `2`，数字或数字字符串） |

坏行逐条列出「文件 第 N 行：原因」，包括：空行、不是合法 JSON、缺 id、缺 goal、缺 action、档位越界。
有任一坏行退出码 1。

## 报告内容

题数、像人率（2 档占比）、可行率（≥1 档占比）、0 档数、逐档计数（2 / 1 / 0）、跳过行与无档位题数，外加分版本表。
报告只用聚合数字与文件名，不含逐题原文，也不含个人/敏感信息。

## 退出码

| 退出码 | 含义 |
| --- | --- |
| 0 | 正常 |
| 1 | 数据错误：目录里没有 `v*.jsonl`、目录不可读、`--check` 发现坏行、统计子进程失败 |
| 2 | 参数错误：未知参数、缺参数值 |

## 测试

```bash
node tools/test-eval-run.mjs
```

用临时 fixture 目录跑 `--check` 正常/坏行、`--json` 字段、`--write` 写盘（只写临时目录），
末行打印 `eval-run: X passed / Y failed`；有失败退出 1。

## 和 mc-hle-score 的关系

- 默认目录：直接跑 `node tools/mc-hle-score.mjs --all --json` 并解析结果；
- 自定义 `--dir`：对每个文件跑 `--file <path> --json`，再按同一公式汇总。

因此两个工具的数字必然一致；本工具不重新实现统计逻辑，只加校验与报告。
