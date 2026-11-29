#!/usr/bin/env node
// tools/mc-hle-score.mjs
// MC-HLE 盲评统计器：读取 docs/eval/mc-hle-v*.jsonl（每行一个 JSON 对象），
// 统计题数、像人率（2 档占比）、可行率（≥1 档占比）、0 档数、跳过行数，
// 并逐条列出 1 档 / 0 档（id、goal、action、情境前 40 字）。
//
// 用法：
//   node tools/mc-hle-score.mjs --file <path> [--json] [--fail-on-zero]
//   node tools/mc-hle-score.mjs --all [--json] [--fail-on-zero]
//
// 零第三方依赖：只用 node:fs / node:path。

import fs from 'node:fs';
import path from 'node:path';

// ---------- 路径 ----------

// 脚本所在目录（Node 20.11+ 有 import.meta.dirname；旧版回退到 argv[1]）
const SCRIPT_DIR = import.meta.dirname ?? path.dirname(path.resolve(process.argv[1] || '.'));
const REPO_ROOT = path.resolve(SCRIPT_DIR, '..');
const EVAL_DIR = path.join(REPO_ROOT, 'docs', 'eval');

// 只认 docs/eval/mc-hle-v<数字>.jsonl
const FILE_RE = /^mc-hle-v(\d+)\.jsonl$/;

// 情境摘要截断长度（按字符数，不是显示宽度）
const BRIEF_LEN = 40;

// ---------- 小工具 ----------

// 用法错误：统一走退出码 2
class UsageError extends Error {}

// 是否宽字符（CJK / 全角 / emoji），用于按显示宽度对齐表格
function isWide(cp) {
  return (
    (cp >= 0x1100 && cp <= 0x115f) || // 韩文字母
    (cp >= 0x2e80 && cp <= 0xa4cf) || // CJK 部首、汉字、假名等
    (cp >= 0xac00 && cp <= 0xd7a3) || // 韩文音节
    (cp >= 0xf900 && cp <= 0xfaff) || // CJK 兼容汉字
    (cp >= 0xfe30 && cp <= 0xfe4f) || // CJK 兼容标点
    (cp >= 0xff00 && cp <= 0xff60) || // 全角 ASCII
    (cp >= 0xffe0 && cp <= 0xffe6) // 全角符号
  );
}

// 终端显示宽度：宽字符算 2，其余算 1
function displayWidth(s) {
  let w = 0;
  for (const ch of String(s)) {
    w += isWide(ch.codePointAt(0)) ? 2 : 1;
  }
  return w;
}

// 按显示宽度右补空格
function padDisplay(s, width) {
  return String(s) + ' '.repeat(Math.max(0, width - displayWidth(s)));
}

// 百分比：保留一位小数；分母为 0 时返回 '-'
function fmtRate(rate) {
  return rate === null ? '-' : (rate * 100).toFixed(1) + '%';
}

// 情境截断：前 n 个字，超出加省略号
function brief(situation, n = BRIEF_LEN) {
  const text = typeof situation === 'string' ? situation.trim() : '';
  return text.length > n ? text.slice(0, n) + '…' : text;
}

// 路径显示：优先相对当前目录，统一用 / 分隔
function displayPath(absPath) {
  const rel = path.relative(process.cwd(), absPath);
  const chosen = rel && !rel.startsWith('..') && !path.isAbsolute(rel) ? rel : absPath;
  return chosen.split(path.sep).join('/');
}

// 版本标签：从文件名提取 v<数字>，提取不到就用不带扩展名的文件名
function versionLabel(absPath) {
  const base = path.basename(absPath);
  const m = FILE_RE.exec(base);
  return m ? 'v' + m[1] : path.basename(base, path.extname(base));
}

// ---------- 解析 ----------

// 解析 draft_verdict.current_behavior；返回 0/1/2，缺失或非法返回 null
function readTier(obj) {
  const raw = obj?.draft_verdict?.current_behavior;
  if (typeof raw === 'number' && Number.isInteger(raw) && raw >= 0 && raw <= 2) {
    return raw;
  }
  if (typeof raw === 'string' && /^[012]$/.test(raw.trim())) {
    return Number(raw.trim());
  }
  return null;
}

function idOf(obj) {
  return typeof obj?.id === 'string' && obj.id.trim() ? obj.id.trim() : '(无 id)';
}

function goalOf(obj) {
  const goal = obj?.current_behavior?.goal;
  return typeof goal === 'string' && goal ? goal : '-';
}

function actionOf(obj) {
  const action = obj?.current_behavior?.action;
  return typeof action === 'string' && action ? action : '-';
}

function situationOf(obj) {
  return typeof obj?.situation === 'string' ? obj.situation.trim() : '';
}

// 统计单个文件。坏行/空行计入 skipped，不中断。
function scoreFile(absPath) {
  const display = displayPath(absPath);
  if (!fs.existsSync(absPath)) {
    throw new Error('文件不存在：' + display);
  }
  if (!fs.statSync(absPath).isFile()) {
    throw new Error('不是文件：' + display);
  }

  let raw;
  try {
    raw = fs.readFileSync(absPath, 'utf8');
  } catch (err) {
    throw new Error('读取失败：' + display + '（' + err.message + '）');
  }

  // 去掉可能存在的 BOM，避免第一行被误判成坏 JSON
  if (raw.charCodeAt(0) === 0xfeff) raw = raw.slice(1);

  const lines = raw.split(/\r?\n/);
  // 文件末尾的换行会产生一个空元素，它不算“空行”，不纳入 skipped
  if (lines.length > 0 && lines[lines.length - 1] === '') lines.pop();

  const counts = {
    lines: lines.length,
    total: 0, // 成功解析的题数
    scored: 0, // 其中 draft_verdict 合法的题数（算比率的分母）
    tier2: 0,
    tier1: 0,
    tier0: 0,
    skipped: 0, // 空行 / 坏 JSON
    unscored: 0, // 合法 JSON 但缺档位或档位非法
    likeHumanRate: null, // 2 档占比
    feasibleRate: null, // ≥1 档占比
  };
  const skippedLines = [];
  const unscoredIds = [];
  const items = []; // 只收 1 档和 0 档，供逐条列出
  const zeroItems = [];

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const lineNo = i + 1;

    if (line.trim() === '') {
      counts.skipped++;
      skippedLines.push(lineNo);
      continue;
    }

    let obj;
    try {
      obj = JSON.parse(line);
    } catch {
      counts.skipped++;
      skippedLines.push(lineNo);
      continue;
    }

    if (!obj || typeof obj !== 'object' || Array.isArray(obj)) {
      counts.skipped++;
      skippedLines.push(lineNo);
      continue;
    }

    counts.total++;
    const tier = readTier(obj);
    if (tier === null) {
      counts.unscored++;
      unscoredIds.push(idOf(obj));
      continue;
    }

    counts.scored++;
    counts['tier' + tier]++;

    if (tier < 2) {
      const item = {
        id: idOf(obj),
        tier,
        goal: goalOf(obj),
        action: actionOf(obj),
        situation: situationOf(obj),
      };
      items.push(item);
      if (tier === 0) zeroItems.push(item);
    }
  }

  if (counts.scored > 0) {
    counts.likeHumanRate = counts.tier2 / counts.scored;
    counts.feasibleRate = (counts.tier2 + counts.tier1) / counts.scored;
  }

  return {
    file: display,
    version: versionLabel(absPath),
    counts,
    skippedLines,
    unscoredIds,
    items,
    zeroItems,
  };
}

// 扫描 docs/eval/mc-hle-v*.jsonl，按版本号升序
function collectAllFiles() {
  let names;
  try {
    names = fs.readdirSync(EVAL_DIR);
  } catch {
    throw new Error('无法读取目录：' + EVAL_DIR);
  }

  const found = names
    .map((name) => {
      const m = FILE_RE.exec(name);
      return m ? { name, version: Number(m[1]) } : null;
    })
    .filter(Boolean)
    .sort((a, b) => a.version - b.version || a.name.localeCompare(b.name));

  if (found.length === 0) {
    throw new Error('目录里没有 mc-hle-v*.jsonl：' + displayPath(EVAL_DIR));
  }
  return found.map(({ name }) => path.join(EVAL_DIR, name));
}

// ---------- 输出 ----------

function printHelp() {
  console.log(`MC-HLE 盲评统计器

用法：
  node tools/mc-hle-score.mjs --file <path>   统计单个 jsonl 文件
  node tools/mc-hle-score.mjs --all           扫描 docs/eval/mc-hle-v*.jsonl 并对比

选项：
  --file <path>    统计指定文件（相对路径按当前目录解析）
  --all            扫描 docs/eval/mc-hle-v*.jsonl，按版本号升序
  --json           输出机器可读 JSON（CI 用），不输出人类可读文本
  --fail-on-zero   存在 0 档时退出码 1，否则 0
  -h, --help       打印本帮助

指标口径：
  题数      成功解析的题数（不含跳过行）
  像人率    2 档数 / 有效评分数
  可行率    ≥1 档数 / 有效评分数
  0 档数    判 0 档的题数
  跳过      空行或坏 JSON 行数（文件末尾换行不算空行）
  无档位    缺 draft_verdict.current_behavior 或值不在 0/1/2 的题数

退出码：
  0  正常
  1  --fail-on-zero 且存在 0 档
  2  参数错误或文件不存在

示例：
  node tools/mc-hle-score.mjs --file docs/eval/mc-hle-v3.jsonl
  node tools/mc-hle-score.mjs --all
  node tools/mc-hle-score.mjs --all --json
  node tools/mc-hle-score.mjs --file docs/eval/mc-hle-v0.jsonl --fail-on-zero
`);
}

// 逐条列出 1 档 / 0 档（id、goal、action、情境前 40 字），列按显示宽度对齐
function printItems(items, title) {
  console.log(title + '共 ' + items.length + ' 条：');
  if (items.length === 0) {
    console.log('  （无）');
    return;
  }

  const idW = Math.max(...items.map((it) => displayWidth(it.id)));
  const goalW = Math.max(...items.map((it) => displayWidth('goal=' + it.goal)));
  const actionW = Math.max(...items.map((it) => displayWidth('action=' + it.action)));

  for (const it of items) {
    const line =
      '  ' +
      padDisplay(it.id, idW) +
      '  ' +
      padDisplay('goal=' + it.goal, goalW) +
      '  ' +
      padDisplay('action=' + it.action, actionW) +
      '  ' +
      brief(it.situation);
    console.log(line.trimEnd());
  }
}

// 单文件人类可读输出
function printFileReport(result) {
  const c = result.counts;
  console.log('文件：' + result.file);
  console.log('题数：' + c.total);
  console.log('像人率（2 档）：' + fmtRate(c.likeHumanRate) + '（' + c.tier2 + '/' + c.scored + '）');
  console.log('可行率（≥1 档）：' + fmtRate(c.feasibleRate) + '（' + (c.tier2 + c.tier1) + '/' + c.scored + '）');
  console.log('0 档数：' + c.tier0);
  console.log(
    '跳过：' + c.skipped + ' 行' + (result.skippedLines.length ? '（第 ' + result.skippedLines.join('、') + ' 行）' : '')
  );
  console.log(
    '无档位：' + c.unscored + ' 题' + (result.unscoredIds.length ? '（' + result.unscoredIds.join('、') + '）' : '')
  );
  console.log('');

  printItems(
    result.items.filter((it) => it.tier === 1),
    '1 档（可行但机械）'
  );
  console.log('');
  printItems(result.zeroItems, '0 档（明显不对）');
}

// 多文件对比表（版本 / 题数 / 像人率 / 可行率 / 0 档数）
function printAllTable(results) {
  const header = ['版本', '题数', '像人率', '可行率', '0档数'];
  const rows = results.map((r) => [
    r.version,
    String(r.counts.total),
    fmtRate(r.counts.likeHumanRate),
    fmtRate(r.counts.feasibleRate),
    String(r.counts.tier0),
  ]);

  // 按显示宽度算每列宽度，保证中文表头与数字对齐
  const widths = header.map((h, col) =>
    Math.max(displayWidth(h), ...rows.map((row) => displayWidth(row[col])))
  );
  const formatRow = (cells) => cells.map((cell, col) => padDisplay(cell, widths[col])).join('  ').trimEnd();

  console.log(formatRow(header));
  for (const row of rows) console.log(formatRow(row));

  // 有容错/未评分时补一行说明，没问题的文件不刷屏
  for (const r of results) {
    if (r.counts.skipped > 0) {
      console.log('注：' + r.version + ' 跳过 ' + r.counts.skipped + ' 行（第 ' + r.skippedLines.join('、') + ' 行）');
    }
    if (r.counts.unscored > 0) {
      console.log('注：' + r.version + ' 无档位 ' + r.counts.unscored + ' 题（' + r.unscoredIds.join('、') + '）');
    }
  }
}

// 机器可读 JSON
function buildJsonPayload(mode, results) {
  const files = results.map((r) => ({
    file: r.file,
    version: r.version,
    counts: r.counts,
    skippedLines: r.skippedLines,
    unscoredIds: r.unscoredIds,
    items: r.items,
  }));

  const summary = {
    files: files.length,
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
  for (const f of files) {
    summary.total += f.counts.total;
    summary.scored += f.counts.scored;
    summary.tier2 += f.counts.tier2;
    summary.tier1 += f.counts.tier1;
    summary.tier0 += f.counts.tier0;
    summary.skipped += f.counts.skipped;
    summary.unscored += f.counts.unscored;
  }
  if (summary.scored > 0) {
    summary.likeHumanRate = summary.tier2 / summary.scored;
    summary.feasibleRate = (summary.tier2 + summary.tier1) / summary.scored;
  }

  return { mode, files, summary };
}

// ---------- 参数 ----------

function parseArgs(argv) {
  const opts = { file: null, all: false, json: false, failOnZero: false, help: false };

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    switch (arg) {
      case '--file':
        if (i + 1 >= argv.length || argv[i + 1].startsWith('--')) {
          throw new UsageError('--file 缺少路径参数');
        }
        opts.file = argv[++i];
        break;
      case '--all':
        opts.all = true;
        break;
      case '--json':
        opts.json = true;
        break;
      case '--fail-on-zero':
        opts.failOnZero = true;
        break;
      case '-h':
      case '--help':
        opts.help = true;
        break;
      default:
        throw new UsageError('未知参数：' + arg);
    }
  }
  return opts;
}

// ---------- 主流程 ----------

function main(argv) {
  // 无参数：打印帮助并成功退出
  if (argv.length === 0) {
    printHelp();
    return 0;
  }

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

  if (opts.all && opts.file) {
    console.error('错误：--all 与 --file 不能同时使用。');
    return 2;
  }
  if (!opts.all && !opts.file) {
    console.error('错误：需要 --file <path> 或 --all。');
    console.error('用 --help 查看用法。');
    return 2;
  }

  let results;
  try {
    const targets = opts.all
      ? collectAllFiles()
      : [path.resolve(process.cwd(), opts.file)];
    results = targets.map((absPath) => scoreFile(absPath));
  } catch (err) {
    console.error('错误：' + err.message);
    return 2;
  }

  const mode = opts.all ? 'all' : 'file';
  const payload = buildJsonPayload(mode, results);

  if (opts.json) {
    console.log(JSON.stringify(payload, null, 2));
  } else if (mode === 'all') {
    printAllTable(results);
  } else {
    printFileReport(results[0]);
  }

  // --fail-on-zero：存在 0 档则退出码 1
  if (opts.failOnZero) {
    const totalZero = payload.summary.tier0;
    const message =
      totalZero > 0
        ? '[fail-on-zero] 0 档合计 ' + totalZero + ' 条，退出码 1。'
        : '[fail-on-zero] 0 档 0 条，退出码 0。';
    if (opts.json) {
      // 保持 stdout 只有 JSON，提示走 stderr
      console.error(message);
    } else {
      console.log('');
      console.log(message);
    }
    return totalZero > 0 ? 1 : 0;
  }

  return 0;
}

process.exitCode = main(process.argv.slice(2));
