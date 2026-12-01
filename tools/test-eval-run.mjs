#!/usr/bin/env node
/**
 * test-eval-run —— 用临时 fixture 验证 tools/eval-run.mjs 的校验 / 统计 / 写报告。
 *
 * 不依赖 Minecraft、不写仓库文件（--write 只写临时目录）；CI 可以跑。
 *   node tools/test-eval-run.mjs
 */

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.join(HERE, '..');
const RUN = path.join(HERE, 'eval-run.mjs');
const REAL_EVAL = path.join(ROOT, 'docs', 'eval');
const REAL_BEFORE = fs.existsSync(REAL_EVAL)
  ? fs.readdirSync(REAL_EVAL).filter((n) => /^report-/.test(n)).sort().join(',')
  : ''

let pass = 0;
let fail = 0;
function t(name, cond, detail = '') {
  if (cond) {
    pass++;
  } else {
    fail++;
    console.log('  FAIL ' + name + (detail ? '  (' + detail + ')' : ''));
  }
}

// ---------- fixture ----------

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'eval-run-fixture-'));
const evalDir = path.join(tmp, 'eval');
const badDir = path.join(tmp, 'bad');
const emptyDir = path.join(tmp, 'empty');
const nullActionDir = path.join(tmp, 'null-action');
const outDir = path.join(tmp, 'out', 'nested');

function entry({ id, tier, goal = 'idle', action = 'WANDER' }) {
  return {
    id,
    situation: 'fixture 情境（不含个人/敏感信息）',
    snapshot: { t: 0, tick: 0, pos: [0, 70, 0], feature: { hp: 20, food: 17 } },
    current_behavior: { goal, action },
    draft_verdict: { current_behavior: tier, scale: '2=像人 1=可行但机械 0=明显不对' },
  };
}

function writeJsonl(dir, name, rows) {
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(
    path.join(dir, name),
    rows.map((r) => (typeof r === 'string' ? r : JSON.stringify(r))).join('\n') + '\n',
    'utf8'
  );
}

// 正常 fixture：v0 = 2 档 + 0 档；v1 = 1 档。合计 3 题。
writeJsonl(evalDir, 'mc-hle-v0.jsonl', [
  entry({ id: 'fx-0001', tier: 2 }),
  entry({ id: 'fx-0002', tier: 0, goal: 'survive', action: 'ATTACK' }),
]);
writeJsonl(evalDir, 'mc-hle-v1.jsonl', [entry({ id: 'fx-0003', tier: 1, goal: 'gather_wood', action: 'GATHER' })]);

// 坏 fixture：1 好 + 5 坏（坏 JSON / 缺 action / 空行 / 缺 id / 档位越界）
writeJsonl(badDir, 'mc-hle-v0.jsonl', [
  entry({ id: 'fx-bad-1', tier: 1 }),
  '{"id":"fx-bad-2",',
  { id: 'fx-bad-3', current_behavior: { goal: 'idle' }, draft_verdict: { current_behavior: 1 } },
  '',
  { current_behavior: { goal: 'idle', action: 'WANDER' }, draft_verdict: { current_behavior: 1 } },
  entry({ id: 'fx-bad-6', tier: 9 }),
]);

fs.mkdirSync(emptyDir, { recursive: true });

// 真实题集里反射/原地决策的 action 是 null（如 shelter），--check 必须放行
writeJsonl(nullActionDir, 'mc-hle-v0.jsonl', [
  {
    id: 'fx-null-1',
    current_behavior: { goal: 'shelter', action: null, basis: 'rule' },
    draft_verdict: { current_behavior: 2 },
  },
]);

// ---------- 运行器 ----------

function run(args) {
  const r = spawnSync(process.execPath, [RUN, ...args], { encoding: 'utf8', cwd: ROOT });
  return { code: r.status, out: r.stdout || '', err: r.stderr || '' };
}

function jsonOf(res) {
  try {
    return JSON.parse(res.out);
  } catch {
    return null;
  }
}

// ---------- 1. 帮助 / 参数错误 ----------

const help = run(['--help']);
t('--help 退出码 0', help.code === 0, String(help.code));
t('--help 列出 --check', help.out.includes('--check'));
t('--help 列出退出码说明', help.out.includes('退出码'));
t('--help 列出统计口径', help.out.includes('像人率'));

const unknown = run(['--nope']);
t('未知参数退出码 2', unknown.code === 2, String(unknown.code));
t('未知参数有清晰报错', unknown.err.includes('未知参数'));

const missingValue = run(['--dir']);
t('--dir 缺值退出码 2', missingValue.code === 2, String(missingValue.code));

// ---------- 2. --check 正常 ----------

const check = run(['--check', '--json', '--dir', evalDir]);
const checkJson = jsonOf(check);
t('check 正常退出码 0', check.code === 0, check.err.slice(0, 120));
t('check 输出合法 JSON', checkJson !== null);
if (checkJson) {
  t('check mode=check', checkJson.mode === 'check');
  t('check ok=true', checkJson.ok === true);
  t('check 文件数 = 2', checkJson.files.length === 2, String(checkJson.files.length));
  t('check 总行数 = 3', checkJson.entries === 3, String(checkJson.entries));
  t('check 问题数 = 0', checkJson.invalidCount === 0, String(checkJson.invalidCount));
  t('check 版本升序 v0,v1', checkJson.files.map((f) => f.version).join(',') === 'v0,v1');
  t('check 每文件无坏行', checkJson.files.every((f) => f.invalid.length === 0));
  t('check 每文件带 entries', checkJson.files.every((f) => typeof f.entries === 'number' && f.entries > 0));
}

const checkHuman = run(['--check', '--dir', evalDir]);
t('check 人读模式退出码 0', checkHuman.code === 0, checkHuman.err.slice(0, 120));
t('check 人读输出含「0 处问题」', checkHuman.out.includes('0 处问题'));

const nullCheck = run(['--check', '--json', '--dir', nullActionDir]);
t('check 接受 action=null（反射无动作）', nullCheck.code === 0, nullCheck.err.slice(0, 120));
const nullJson = jsonOf(nullCheck);
t('action=null 的文件问题数 0', nullJson !== null && nullJson.invalidCount === 0);

// ---------- 3. --check 坏行 ----------

const bad = run(['--check', '--json', '--dir', badDir]);
const badJson = jsonOf(bad);
t('check 坏行退出码 1', bad.code === 1, String(bad.code));
t('check 坏行仍输出合法 JSON', badJson !== null);
if (badJson) {
  t('check 坏行 ok=false', badJson.ok === false);
  t('check 坏行问题数 = 5', badJson.invalidCount === 5, String(badJson.invalidCount));
  t('check 坏行总行数 = 6', badJson.entries === 6, String(badJson.entries));
  const reasons = badJson.files
    .flatMap((f) => f.invalid.flatMap((inv) => inv.reasons))
    .join('|');
  t('check 报「不是合法 JSON」', reasons.includes('不是合法 JSON'), reasons);
  t('check 报缺 action', reasons.includes('current_behavior.action'), reasons);
  t('check 报空行', reasons.includes('空行'), reasons);
  t('check 报缺 id', reasons.includes('id 缺失'), reasons);
  t('check 报档位越界', reasons.includes('draft_verdict.current_behavior'), reasons);
}
t('check 坏行 stderr 有错误提示', bad.err.includes('错误'));

// ---------- 4. 无文件 / 目录不存在 ----------

const empty = run(['--check', '--json', '--dir', emptyDir]);
const emptyJson = jsonOf(empty);
t('无 v*.jsonl 退出码 1', empty.code === 1, String(empty.code));
t('无文件 JSON ok=false', emptyJson !== null && emptyJson.ok === false);
t('无文件 JSON 带 error', emptyJson !== null && String(emptyJson.error).includes('没有 mc-hle-v'));
t('无文件 stderr 清晰', empty.err.includes('目录里没有'));

const missingDir = run(['--check', '--dir', path.join(tmp, 'no-such-dir')]);
t('目录不存在退出码 1', missingDir.code === 1, String(missingDir.code));
t('目录不存在报错清晰', missingDir.err.includes('无法读取目录'));

// ---------- 5. 统计（默认 / --json） ----------

const stats = run(['--json', '--dir', evalDir]);
const statsJson = jsonOf(stats);
t('统计退出码 0', stats.code === 0, stats.err.slice(0, 120));
t('统计输出合法 JSON', statsJson !== null);
if (statsJson) {
  t('统计 mode=report', statsJson.mode === 'report');
  t('统计 summary.files=2', statsJson.summary.files === 2, String(statsJson.summary.files));
  t('统计题数 = 3', statsJson.summary.total === 3, String(statsJson.summary.total));
  t('统计有效评分 = 3', statsJson.summary.scored === 3, String(statsJson.summary.scored));
  t('统计 2 档 = 1', statsJson.summary.tier2 === 1, String(statsJson.summary.tier2));
  t('统计 1 档 = 1', statsJson.summary.tier1 === 1, String(statsJson.summary.tier1));
  t('统计 0 档 = 1', statsJson.summary.tier0 === 1, String(statsJson.summary.tier0));
  t('像人率 = 1/3', Math.abs(statsJson.summary.likeHumanRate - 1 / 3) < 1e-9, String(statsJson.summary.likeHumanRate));
  t('可行率 = 2/3', Math.abs(statsJson.summary.feasibleRate - 2 / 3) < 1e-9, String(statsJson.summary.feasibleRate));
  t('统计含 generatedAt', typeof statsJson.generatedAt === 'string' && statsJson.generatedAt.length > 0);
  t('每文件带 counts', statsJson.files.every((f) => f.counts && typeof f.counts.total === 'number'));
}

const statsHuman = run(['--dir', evalDir]);
t('统计人读退出码 0', statsHuman.code === 0, statsHuman.err.slice(0, 120));
t('统计人读含「像人率」', statsHuman.out.includes('像人率'));
t('统计人读含「逐档计数」', statsHuman.out.includes('逐档计数'));
t('统计人读含「0 档数」', statsHuman.out.includes('0 档数'));
t('统计人读含版本行 v1', /(^|\n)\s*v1\b/.test(statsHuman.out));

// ---------- 6. --write ----------

const write = run(['--write', '--dir', evalDir, '--out', outDir, '--json']);
const writeJson = jsonOf(write);
t('--write 退出码 0', write.code === 0, write.err.slice(0, 120));
t('--write 输出合法 JSON', writeJson !== null);
t('--write 输出带 written', writeJson !== null && !!writeJson.written);

const mdNames = fs.existsSync(outDir)
  ? fs.readdirSync(outDir).filter((n) => /^report-\d{8}-\d{4}\.md$/.test(n))
  : [];
const jsonNames = fs.existsSync(outDir)
  ? fs.readdirSync(outDir).filter((n) => /^report-\d{8}-\d{4}\.json$/.test(n))
  : [];
t('--write 生成 1 个 md', mdNames.length === 1, mdNames.join(','));
t('--write 生成 1 个 json', jsonNames.length === 1, jsonNames.join(','));
t('--out 目录自动创建', fs.existsSync(outDir));

if (mdNames.length === 1) {
  const mdPath = path.join(outDir, mdNames[0]);
  const md = fs.readFileSync(mdPath, 'utf8');
  t('md 含「像人率」', md.includes('像人率'));
  t('md 含「逐档计数」', md.includes('逐档计数'));
  t('md 含分版本表', md.includes('| 版本 |'));
  t('md 用 LF 换行', !md.includes('\r'));
  t('md 不改真实 docs/eval 之外路径', mdPath.startsWith(outDir));
}

if (jsonNames.length === 1) {
  let reportJson = null;
  try {
    reportJson = JSON.parse(fs.readFileSync(path.join(outDir, jsonNames[0]), 'utf8'));
  } catch {
    reportJson = null;
  }
  t('报告 json 可解析', reportJson !== null);
  if (reportJson) {
    t('报告 json summary.total=3', reportJson.summary.total === 3, String(reportJson.summary.total));
    t('报告 json 文件数 = 2', reportJson.files.length === 2, String(reportJson.files.length));
    t('报告 json 无 items（不含逐题原文）', !('items' in reportJson));
  }
}

if (writeJson && writeJson.written) {
  t('written.md 指向存在的文件', fs.existsSync(writeJson.written.md), String(writeJson.written.md));
  t('written.json 指向存在的文件', fs.existsSync(writeJson.written.json), String(writeJson.written.json));
}

t(
  '--write 未污染真实 docs/eval',
  fs.readdirSync(REAL_EVAL).filter((n) => /^report-/.test(n)).sort().join(',') === REAL_BEFORE
);

// ---------- 7. --check + --write 门禁 ----------

const gateOut = path.join(tmp, 'gate-out');
const gate = run(['--check', '--write', '--dir', badDir, '--out', gateOut]);
t('check+write 坏行退出码 1', gate.code === 1, String(gate.code));
t('check+write 坏行不写报告', !fs.existsSync(gateOut) || fs.readdirSync(gateOut).length === 0);

const gateOkOut = path.join(tmp, 'gate-ok');
const gateOk = run(['--check', '--write', '--dir', evalDir, '--out', gateOkOut, '--json']);
t('check+write 正常退出码 0', gateOk.code === 0, gateOk.err.slice(0, 120));
t(
  'check+write 正常写出 2 个文件',
  fs.existsSync(gateOkOut) && fs.readdirSync(gateOkOut).length === 2,
  fs.existsSync(gateOkOut) ? String(fs.readdirSync(gateOkOut).length) : '目录不存在'
);

// ---------- 收尾 ----------

fs.rmSync(tmp, { recursive: true, force: true });
console.log('');
console.log(`eval-run: ${pass} passed / ${fail} failed`);
if (fail > 0) process.exit(1);
