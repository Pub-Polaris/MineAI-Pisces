#!/usr/bin/env node
// tools/eval-run.mjs
// MC-HLE 评估运行器：统计 docs/eval/mc-hle-v*.jsonl 的盲评档位，
// 可选校验数据完整性（--check）、写报告文件（--write）。
//
// 用法：
//   node tools/eval-run.mjs [--dir <eval目录>] [--out <报告目录>] [--check] [--write] [--json]
//
// 统计口径复用 tools/mc-hle-score.mjs，不在本文件里重新实现一遍：
//   · 默认目录（docs/eval）：跑 `node tools/mc-hle-score.mjs --all --json`，直接取其 files/summary；
//   · 自定义目录（--dir）：对每个 mc-hle-v*.jsonl 跑 `--file <path> --json`，再按同一公式汇总。
// 零第三方依赖：只用 node:fs / node:path / node:child_process。

import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// ---------- 路径 ----------

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');
const DEFAULT_DIR = path.join(REPO_ROOT, 'docs', 'eval');
const DEFAULT_OUT = DEFAULT_DIR;
const SCORER = path.join(SCRIPT_DIR, 'mc-hle-score.mjs');

// 只认 mc-hle-v<数字>.jsonl（与 mc-hle-score.mjs 一致）
const FILE_RE = /^mc-hle-v(\d+)\.jsonl$/;

// ---------- 小工具 ----------

// 数据/IO 错误：统一退出码 1（参数错误走 UsageError → 2）
class DataError extends Error {}
class UsageError extends Error {}

function nonEmptyString(v) {
  return typeof v === 'string' && v.trim() !== '';
}

// 档位：2 / 1 / 0；数字或字符串数字都接受（与 mc-hle-score.readTier 同口径）
function readScore(obj) {
  const raw = obj?.draft_verdict?.current_behavior;
  if (typeof raw === 'number' && Number.isInteger(raw) && raw >= 0 && raw <= 2) return raw;
  if (typeof raw === 'string' && /^[012]$/.test(raw.trim())) return Number(raw.trim());
  return null;
}

// 是否宽字符（CJK / 全角 / emoji），用于按显示宽度对齐表格
function isWide(cp) {
  return (
    (cp >= 0x1100 && cp <= 0x115f) ||
    (cp >= 0x2e80 && cp <= 0xa4cf) ||
    (cp >= 0xac00 && cp <= 0xd7a3) ||
    (cp >= 0xf900 && cp <= 0xfaff) ||
    (cp >= 0xfe30 && cp <= 0xfe4f) ||
    (cp >= 0xff00 && cp <= 0xff60) ||
    (cp >= 0xffe0 && cp <= 0xffe6)
  );
}

function displayWidth(s) {
  let w = 0;
  for (const ch of String(s)) w += isWide(ch.codePointAt(0)) ? 2 : 1;
  return w;
}

function padDisplay(s, width) {
  return String(s) + ' '.repeat(Math.max(0, width - displayWidth(s)));
}

function fmtRate(rate) {
  return rate === null ? '-' : (rate * 100).toFixed(1) + '%';
}

// 路径显示：优先相对当前目录，统一用 / 分隔
function displayPath(absPath) {
  const rel = path.relative(process.cwd(), absPath);
  const chosen = rel && !rel.startsWith('..') && !path.isAbsolute(rel) ? rel : absPath;
  return chosen.split(path.sep).join('/');
}

function pad2(n) {
  return String(n).padStart(2, '0');
}

// 文件名时间戳：yyyymmdd-HHmm（本地时区）
function stampForFile(d) {
  return (
    d.getFullYear() + pad2(d.getMonth() + 1) + pad2(d.getDate()) + '-' + pad2(d.getHours()) + pad2(d.getMinutes())
  );
}

// 展示用时间：YYYY-MM-DD HH:mm:ss
function formatTime(d) {
  return (
    d.getFullYear() +
    '-' +
    pad2(d.getMonth() + 1) +
    '-' +
    pad2(d.getDate()) +
    ' ' +
    pad2(d.getHours()) +
    ':' +
    pad2(d.getMinutes()) +
    ':' +
    pad2(d.getSeconds())
  );
}

function sameDir(a, b) {
  const norm = (p) => (process.platform === 'win32' ? p.toLowerCase() : p);
  return norm(path.resolve(a)) === norm(path.resolve(b));
}

// ---------- 文件发现 ----------

// 按版本号升序返回 { name, version, path }
function listEvalFiles(dir) {
  let names;
  try {
    names = fs.readdirSync(dir);
  } catch {
    throw new DataError('无法读取目录：' + displayPath(dir));
  }
  const found = names
    .map((name) => {
      const m = FILE_RE.exec(name);
      return m ? { name, versionNum: Number(m[1]), version: 'v' + m[1] } : null;
    })
    .filter(Boolean)
    .sort((a, b) => a.versionNum - b.versionNum || a.name.localeCompare(b.name));

  if (found.length === 0) {
    throw new DataError('目录里没有 mc-hle-v*.jsonl：' + displayPath(dir));
  }
  return found.map((f) => ({ name: f.name, version: f.version, path: path.join(dir, f.name) }));
}

// ---------- 统计（复用 mc-hle-score.mjs） ----------

// 跑 mc-hle-score.mjs 的子进程，返回解析后的 JSON
function runScorer(args) {
  const r = spawnSync(process.execPath, [SCORER, ...args], { encoding: 'utf8', cwd: REPO_ROOT });
  if (r.error) {
    throw new DataError('无法启动 mc-hle-score.mjs：' + r.error.message);
  }
  if (r.status !== 0) {
    const detail = String(r.stderr || r.stdout || '')
      .trim()
      .split(/\r?\n/)
      .filter(Boolean)
      .slice(-3)
      .join(' ');
    throw new DataError('mc-hle-score.mjs 失败（退出码 ' + r.status + '）' + (detail ? '：' + detail : ''));
  }
  let payload;
  try {
    payload = JSON.parse(r.stdout);
  } catch {
    throw new DataError('mc-hle-score.mjs 的输出不是合法 JSON');
  }
  if (!payload || !Array.isArray(payload.files) || !payload.summary) {
    throw new DataError('mc-hle-score.mjs 的输出缺少 files/summary');
  }
  return payload;
}

// 与 mc-hle-score.mjs 的 buildJsonPayload 同公式
function summarize(countsList) {
  const summary = {
    files: countsList.length,
    total: 0,
    scored: 0,
    tier2: 0,
    tier1: 0,
    tier0: 0,
    skipped: 0,
    unscored: 0,
    likeHumanRate: null,
    feasibleRate: null,
  };
  for (const c of countsList) {
    summary.total += c.total;
    summary.scored += c.scored;
    summary.tier2 += c.tier2;
    summary.tier1 += c.tier1;
    summary.tier0 += c.tier0;
    summary.skipped += c.skipped;
    summary.unscored += c.unscored;
  }
  if (summary.scored > 0) {
    summary.likeHumanRate = summary.tier2 / summary.scored;
    summary.feasibleRate = (summary.tier2 + summary.tier1) / summary.scored;
  }
  return summary;
}

// 返回 { files, summary }，files 是 mc-hle-score 的每文件结果
function collectStats(dir) {
  const listed = listEvalFiles(dir);
  if (sameDir(dir, DEFAULT_DIR)) {
    // 默认目录：一次 --all --json，口径完全由 mc-hle-score 决定
    const payload = runScorer(['--all', '--json']);
    return { files: payload.files, summary: payload.summary };
  }
  const files = listed.map((f) => {
    const payload = runScorer(['--file', f.path, '--json']);
    if (!payload.files[0]) {
      throw new DataError('mc-hle-score.mjs 没有返回该文件的统计：' + displayPath(f.path));
    }
    return payload.files[0];
  });
  return { files, summary: summarize(files.map((f) => f.counts)) };
}

// ---------- 校验（--check） ----------

// 逐行校验：id / current_behavior.goal / current_behavior.action / draft_verdict.current_behavior
// 返回 { ok, files:[{file,version,entries,invalid:[{line,reasons,id?}]}], entries, invalidCount }
function validateDir(dir) {
  const listed = listEvalFiles(dir);
  const files = [];
  let entries = 0;
  let invalidCount = 0;

  for (const f of listed) {
    let raw;
    try {
      raw = fs.readFileSync(f.path, 'utf8');
    } catch (err) {
      throw new DataError('读取失败：' + displayPath(f.path) + '（' + err.message + '）');
    }
    if (raw.charCodeAt(0) === 0xfeff) raw = raw.slice(1);

    const lines = raw.split(/\r?\n/);
    // 文件末尾换行产生的空元素不算一行
    if (lines.length > 0 && lines[lines.length - 1] === '') lines.pop();

    const invalid = [];
    for (let i = 0; i < lines.length; i++) {
      entries++;
      const line = lines[i];
      const lineNo = i + 1;

      if (line.trim() === '') {
        invalid.push({ line: lineNo, reasons: ['空行'] });
        continue;
      }

      let obj;
      try {
        obj = JSON.parse(line);
      } catch {
        invalid.push({ line: lineNo, reasons: ['不是合法 JSON'] });
        continue;
      }
      if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
        invalid.push({ line: lineNo, reasons: ['不是 JSON 对象'] });
        continue;
      }

      const reasons = [];
      const id = nonEmptyString(obj.id) ? obj.id.trim() : null;
      const behavior = obj?.current_behavior;
      const goal = behavior?.goal;
      // action 允许 null：反射/原地决策（如 shelter）没有具体动作，mc-hle-score 也按 '-' 显示
      const hasAction = behavior && typeof behavior === 'object' && !Array.isArray(behavior) && 'action' in behavior;
      const action = behavior?.action;
      if (!id) reasons.push('id 缺失或不是非空字符串');
      if (!nonEmptyString(goal)) reasons.push('current_behavior.goal 缺失或不是非空字符串');
      if (!hasAction) reasons.push('current_behavior.action 缺失');
      else if (!(action === null || nonEmptyString(action))) {
        reasons.push('current_behavior.action 不是非空字符串或 null');
      }
      if (readScore(obj) === null) reasons.push('draft_verdict.current_behavior 不是 0/1/2');

      if (reasons.length > 0) {
        invalid.push(id ? { line: lineNo, reasons, id } : { line: lineNo, reasons });
      }
    }

    invalidCount += invalid.length;
    files.push({ file: displayPath(f.path), version: f.version, entries: lines.length, invalid });
  }

  return { ok: invalidCount === 0, files, entries, invalidCount };
}

function buildCheckPayload(check, dir) {
  return {
    mode: 'check',
    dir: displayPath(dir),
    ok: check.ok,
    files: check.files,
    entries: check.entries,
    invalidCount: check.invalidCount,
  };
}

// ---------- 报告 ----------

function buildReportPayload(stats, dir) {
  return {
    mode: 'report',
    dir: displayPath(dir),
    generatedAt: formatTime(new Date()),
    files: stats.files.map((f) => ({ file: f.file, version: f.version, counts: f.counts })),
    summary: stats.summary,
  };
}

function renderMarkdown(payload) {
  const s = payload.summary;
  const lines = [];
  lines.push('# MC-HLE 评估报告');
  lines.push('');
  lines.push('- 目录：`' + payload.dir + '`');
  lines.push('- 生成时间：' + payload.generatedAt);
  lines.push('- 题数：' + s.total);
  lines.push('- 像人率（2 档）：' + fmtRate(s.likeHumanRate) + '（' + s.tier2 + '/' + s.scored + '）');
  lines.push('- 可行率（≥1 档）：' + fmtRate(s.feasibleRate) + '（' + (s.tier2 + s.tier1) + '/' + s.scored + '）');
  lines.push('- 0 档数：' + s.tier0);
  lines.push('- 逐档计数：2 档 ' + s.tier2 + ' / 1 档 ' + s.tier1 + ' / 0 档 ' + s.tier0);
  lines.push('- 跳过行：' + s.skipped + '；无档位：' + s.unscored + ' 题');
  lines.push('');
  lines.push('## 分版本');
  lines.push('');
  lines.push('| 版本 | 文件 | 题数 | 2 档 | 1 档 | 0 档 | 像人率 | 可行率 |');
  lines.push('| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |');
  for (const f of payload.files) {
    const c = f.counts;
    lines.push(
      '| ' +
        f.version +
        ' | `' +
        f.file +
        '` | ' +
        c.total +
        ' | ' +
        c.tier2 +
        ' | ' +
        c.tier1 +
        ' | ' +
        c.tier0 +
        ' | ' +
        fmtRate(c.likeHumanRate) +
        ' | ' +
        fmtRate(c.feasibleRate) +
        ' |'
    );
  }
  lines.push('');
  lines.push('> 统计口径复用 `tools/mc-hle-score.mjs`（2 档=像人，1 档=可行但机械，0 档=明显不对）。');
  lines.push('');
  return lines.join('\n');
}

function printStats(stats, dir) {
  const s = stats.summary;
  console.log('eval-run：' + displayPath(dir));
  console.log('题数：' + s.total);
  console.log('像人率（2 档）：' + fmtRate(s.likeHumanRate) + '（' + s.tier2 + '/' + s.scored + '）');
  console.log('可行率（≥1 档）：' + fmtRate(s.feasibleRate) + '（' + (s.tier2 + s.tier1) + '/' + s.scored + '）');
  console.log('0 档数：' + s.tier0);
  console.log('逐档计数：2 档 ' + s.tier2 + ' / 1 档 ' + s.tier1 + ' / 0 档 ' + s.tier0);
  console.log('跳过：' + s.skipped + ' 行；无档位：' + s.unscored + ' 题');
  console.log('');

  const header = ['版本', '题数', '2档', '1档', '0档', '像人率', '可行率'];
  const rows = stats.files.map((f) => {
    const c = f.counts;
    return [
      f.version,
      String(c.total),
      String(c.tier2),
      String(c.tier1),
      String(c.tier0),
      fmtRate(c.likeHumanRate),
      fmtRate(c.feasibleRate),
    ];
  });
  const widths = header.map((h, col) => Math.max(displayWidth(h), ...rows.map((row) => displayWidth(row[col]))));
  const formatRow = (cells) => cells.map((cell, col) => padDisplay(cell, widths[col])).join('  ').trimEnd();
  console.log(formatRow(header));
  for (const row of rows) console.log(formatRow(row));
}

function printCheckHuman(check, dir) {
  console.log('eval-run check：' + displayPath(dir));
  for (const f of check.files) {
    const mark = f.invalid.length > 0 ? '✗' : '✓';
    console.log('  ' + mark + ' ' + f.version + '  ' + f.file + '  ' + f.entries + ' 行');
    for (const inv of f.invalid) {
      const id = inv.id ? '（' + inv.id + '）' : '';
      console.log('      第 ' + inv.line + ' 行' + id + '：' + inv.reasons.join('；'));
    }
  }
  console.log('共 ' + check.files.length + ' 个文件 / ' + check.entries + ' 行，' + check.invalidCount + ' 处问题。');
}

// ---------- 各模式 ----------

function runCheck(dir, opts) {
  const check = validateDir(dir);
  if (opts.json) {
    console.log(JSON.stringify(buildCheckPayload(check, dir), null, 2));
  } else {
    printCheckHuman(check, dir);
  }
  if (!check.ok) {
    console.error('错误：共 ' + check.invalidCount + ' 处问题。');
    return 1;
  }
  return 0;
}

function runReport(stats, dir, opts) {
  if (opts.json) {
    console.log(JSON.stringify(buildReportPayload(stats, dir), null, 2));
    return 0;
  }
  printStats(stats, dir);
  return 0;
}

function runWrite(stats, dir, outDir, opts) {
  const now = new Date();
  const base = 'report-' + stampForFile(now);
  const payload = buildReportPayload(stats, dir);
  payload.generatedAt = formatTime(now);

  try {
    fs.mkdirSync(outDir, { recursive: true });
  } catch (err) {
    throw new DataError('无法创建输出目录：' + displayPath(outDir) + '（' + err.message + '）');
  }

  const mdPath = path.join(outDir, base + '.md');
  const jsonPath = path.join(outDir, base + '.json');
  try {
    fs.writeFileSync(mdPath, renderMarkdown(payload), 'utf8');
    fs.writeFileSync(jsonPath, JSON.stringify(payload, null, 2) + '\n', 'utf8');
  } catch (err) {
    throw new DataError('写报告失败：' + err.message);
  }

  if (opts.json) {
    const withPaths = { ...payload, written: { md: displayPath(mdPath), json: displayPath(jsonPath) } };
    console.log(JSON.stringify(withPaths, null, 2));
    return 0;
  }
  const s = stats.summary;
  console.log('报告已写入：');
  console.log('  ' + displayPath(mdPath));
  console.log('  ' + displayPath(jsonPath));
  console.log(
    '题数 ' +
      s.total +
      '，像人率 ' +
      fmtRate(s.likeHumanRate) +
      '，可行率 ' +
      fmtRate(s.feasibleRate) +
      '，0 档 ' +
      s.tier0 +
      '。'
  );
  return 0;
}

// ---------- 参数 ----------

function parseArgs(argv) {
  const opts = { dir: DEFAULT_DIR, out: DEFAULT_OUT, check: false, write: false, json: false, help: false };
  const valueOf = (flag, i) => {
    if (i + 1 >= argv.length || argv[i + 1].startsWith('--')) {
      throw new UsageError(flag + ' 缺少参数值');
    }
    return argv[i + 1];
  };

  for (let i = 0; i < argv.length; i++) {
    switch (argv[i]) {
      case '--dir':
        opts.dir = valueOf('--dir', i);
        i++;
        break;
      case '--out':
        opts.out = valueOf('--out', i);
        i++;
        break;
      case '--check':
        opts.check = true;
        break;
      case '--write':
        opts.write = true;
        break;
      case '--json':
        opts.json = true;
        break;
      case '-h':
      case '--help':
        opts.help = true;
        break;
      default:
        throw new UsageError('未知参数：' + argv[i]);
    }
  }
  return opts;
}

function printHelp() {
  console.log(`MC-HLE 评估运行器（统计 / 校验 / 写报告）

用法：
  node tools/eval-run.mjs [--dir <eval目录>] [--out <报告目录>] [--check] [--write] [--json]

选项：
  --dir <dir>    eval 目录（默认 docs/eval；只读 mc-hle-v<数字>.jsonl）
  --out <dir>    报告输出目录（默认 docs/eval；--write 时才用，不存在会自动创建）
  --check        只校验：每个 v*.jsonl 每行必须有
                   id / current_behavior.goal / current_behavior.action / draft_verdict.current_behavior(0|1|2)
  --write        写 report-<yyyymmdd-HHmm>.md 与 .json 到 --out
  --json         输出机器可读 JSON（stdout 只有 JSON）
  -h, --help     打印本帮助

统计口径（与 tools/mc-hle-score.mjs 一致）：
  题数      成功解析的题数（不含跳过行）
  像人率    2 档数 / 有效评分数
  可行率    ≥1 档数 / 有效评分数
  0 档数    判 0 档的题数；逐档计数即 2/1/0 档各自数量
  跳过      空行或坏 JSON 行数（文件末尾换行不算空行）
  无档位    缺 draft_verdict.current_behavior 或值不在 0/1/2 的题数

退出码：
  0  正常
  1  数据错误：目录里没有 v*.jsonl / 目录不可读 / --check 发现坏行 / 统计子进程失败
  2  参数错误（未知参数、缺参数值）

示例：
  node tools/eval-run.mjs
  node tools/eval-run.mjs --check --json
  node tools/eval-run.mjs --write --out docs/eval
`);
}

// ---------- 主流程 ----------

function main(argv) {
  let opts;
  try {
    opts = parseArgs(argv);
  } catch (err) {
    console.error('错误：' + err.message);
    console.error('用 --help 查看用法。');
    return 2;
  }

  if (opts.help) {
    printHelp();
    return 0;
  }

  const dir = path.resolve(process.cwd(), opts.dir);
  const outDir = path.resolve(process.cwd(), opts.out);
  const mode = opts.write ? 'write' : opts.check ? 'check' : 'report';

  try {
    if (mode === 'check') {
      return runCheck(dir, opts);
    }

    // 写报告前若同时给了 --check，先当门禁：坏行就不写
    if (mode === 'write' && opts.check) {
      const check = validateDir(dir);
      if (!check.ok) {
        if (opts.json) {
          console.log(JSON.stringify(buildCheckPayload(check, dir), null, 2));
        } else {
          printCheckHuman(check, dir);
        }
        console.error('错误：共 ' + check.invalidCount + ' 处问题，未写报告。');
        return 1;
      }
    }

    const stats = collectStats(dir);
    if (mode === 'write') {
      return runWrite(stats, dir, outDir, opts);
    }
    return runReport(stats, dir, opts);
  } catch (err) {
    if (!(err instanceof DataError)) throw err;
    if (opts.json) {
      console.log(JSON.stringify({ mode, ok: false, error: err.message }, null, 2));
    }
    console.error('错误：' + err.message);
    return 1;
  }
}

process.exitCode = main(process.argv.slice(2));
