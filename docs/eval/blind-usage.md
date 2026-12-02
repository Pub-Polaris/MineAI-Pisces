# MC-HLE 盲评工作表 / 打分器

## 生成工作表

```bash
node tools/eval-sheet.mjs --dir docs/eval --out docs/eval/blind-sheet.md
```

输出 Markdown：每题 id、局面、问题、空档位列。给用户（或第三人）盲评用：
**不要看 id 对应版本、也不要先看 AI 草稿**；档位 2=像人、1=可行但机械、0=明显不对。

## 统计人工档位

把工作表最后一列填成 0/1/2，另存为 JSONL（每行 `{"row":1,"verdict":2}`（row = 表格 # 列））：

```bash
node tools/eval-sheet.mjs --score <verdicts.jsonl> --dir docs/eval [--json]
```

输出人工像人率/可行率/0 档数，并并列显示现有 AI 草稿档位作对照；
坏行（未知 row/id、缺 verdict、非 0/1/2）计入 `badRows` 并跳过；重复 id 不再错配（优先 row）。

## 自测

`node tools/test-eval-sheet.mjs`（fixture：生成/打分/坏行/目录不存在，11 项）。
