#!/usr/bin/env node
/**
 * test-trace-train —— 用临时目录里的合成语料验证 trace-train 的口径与 CLI。
 *
 * 语料是可分的：food < 10 → EAT，否则 WANDER（另加 hp/light/y 三个常量特征、
 * 一个布尔特征 isNight、一个字符串特征 below，用来验证"只取数值键 + 常量丢弃"）。
 * 断言覆盖：配对/样本数、时间切分无泄漏、baseline 与模型准确率、按标签分组、
 * 特征口径、--split / --out / --json、无数据退出码。
 *
 * 不依赖 Minecraft、不写仓库文件；CI 可以跑。
 *   node tools/test-trace-train.mjs
 */

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const TRAIN = path.join(HERE, 'trace-train.mjs')

let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) {
    pass++
  } else {
    fail++
    console.log(`  FAIL ${name}${detail ? '  (' + detail + ')' : ''}`)
  }
}

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'trace-train-fixture-'))
const traceDir = path.join(tmp, 'world')
const emptyDir = path.join(tmp, 'empty')
const outDir = path.join(tmp, 'out')
fs.mkdirSync(traceDir, { recursive: true })
fs.mkdirSync(emptyDir, { recursive: true })

// ------------------------------------------------------------------ 合成语料

const base = 1_700_000_000_000
const rows = []
for (let i = 0; i < 100; i++) {
  const food = i % 20
  const label = food < 10 ? 'EAT' : 'WANDER'
  const goal = label === 'EAT' ? 'eat' : 'idle'
  const t = base + i * 1000
  rows.push({
    k: 'decision', v: 1, t, tick: i * 10, pos: [0, 64, 0], hp: 20, food, goal, action: label,
    basis: 'rule',
    feature: { y: 64, hp: 20, food, light: 12, isNight: i % 2 === 0, below: 'sand' },
  })
  rows.push({ k: 'result', v: 1, t: t + 500, tick: i * 10 + 1, goal, action: label, ok: true, reason: null, tookMs: 100, moved: 1, arrived: false })
}
// 没有 feature 的决策：计入 decisionsWithoutFeature，不产生样本
rows.push({ k: 'decision', v: 1, t: base + 100_500, goal: 'idle', action: 'WANDER', basis: 'rule' })
// 动作与决策不匹配的 result：不配对，计入 unpaired
rows.push({ k: 'decision', v: 1, t: base + 101_000, goal: 'survive', action: 'ATTACK', basis: 'rule', feature: { food: 20, hp: 5, light: 12 } })
rows.push({ k: 'result', v: 1, t: base + 101_500, goal: 'survive', action: 'GATHER', ok: false, reason: 'no-path', tookMs: 50, moved: 0, arrived: false })

fs.writeFileSync(path.join(traceDir, 'trace-fixture.jsonl'), rows.map((r) => JSON.stringify(r)).join('\n') + '\n', 'utf8')

// ------------------------------------------------------------------ 跑工具

function run(args, cwd = ROOT) {
  const r = spawnSync(process.execPath, [TRAIN, ...args], { encoding: 'utf8', cwd, maxBuffer: 32 * 1024 * 1024 })
  return { code: r.status, out: r.stdout || '', err: r.stderr || '' }
}
function parseOut(res) {
  try {
    return JSON.parse(res.out)
  } catch {
    return null
  }
}

// 默认：--json，不写盘（cwd 指到临时目录，确认临时目录里没多出文件）
const tmpBefore = fs.readdirSync(tmp).sort().join(',')
const r1 = run(['--dir', traceDir, '--json'], tmp)
const j = parseOut(r1)
t('trace-train 能跑（--json）', r1.code === 0, r1.err.slice(0, 200))
t('输出是合法 JSON', j !== null, r1.out.slice(0, 120))
t('默认不写盘（临时目录无新文件）', fs.readdirSync(tmp).sort().join(',') === tmpBefore, fs.readdirSync(tmp).join(','))

if (j) {
  // 配对 / 样本 / 切分
  t('配对样本数 = 100（不匹配的 result 不配对）', j.pairedSamples === 100, String(j.pairedSamples))
  t('unpaired = 1（动作不匹配那条）', j.unpaired === 1, String(j.unpaired))
  t('无 feature 的决策 = 1', j.decisionsWithoutFeature === 1, String(j.decisionsWithoutFeature))
  t('入模型样本 = 100', j.used === 100 && j.samples === 100, JSON.stringify({ samples: j.samples, used: j.used }))
  t('类别上限未排除样本', j.excludedSamples === 0, String(j.excludedSamples))
  t('默认 --split=0.8：训练 80 / 验证 20', j.train === 80 && j.val === 20, JSON.stringify({ train: j.train, val: j.val }))

  // 时间切分：验证集最早时间戳 >= 训练集最晚时间戳（无未来信息泄漏）
  t('时间切分标记为无泄漏', j.time && j.time.valMinGteTrainMax === true, JSON.stringify(j.time))
  t('验证集 t >= 训练集最大 t', j.time && j.time.valMin >= j.time.trainMax, JSON.stringify(j.time))

  // 标签 / 类别
  t('类别 = 2（EAT / WANDER）', j.classCount === 2 && j.classes.includes('EAT') && j.classes.includes('WANDER'), JSON.stringify(j.classes))

  // 特征口径：只取数值键；训练集恒定的特征丢弃
  t('数值特征键含 food/hp/light/y', ['food', 'hp', 'light', 'y'].every((k) => (j.featureKeys || []).includes(k)), JSON.stringify(j.featureKeys))
  t('布尔/字符串键不入特征', !(j.featureKeys || []).includes('isNight') && !(j.featureKeys || []).includes('below'), JSON.stringify(j.featureKeys))
  t('可变特征 = 1（food；hp/light/y 恒定被丢弃）', j.features === 1, String(j.features))
  t('常量特征被记录', ['hp', 'light', 'y'].every((k) => (j.constantFeatures || []).includes(k)), JSON.stringify(j.constantFeatures))

  // baseline / 模型
  t('baseline 标签 = EAT（训练集平票按字母序）', j.baseline && j.baseline.label === 'EAT', JSON.stringify(j.baseline))
  t('baseline 验证准确率 = 0.5', j.baseline && j.baseline.valAccuracy === 0.5, JSON.stringify(j.baseline))
  t('模型验证准确率是数字', j.model && typeof j.model.valAccuracy === 'number', JSON.stringify(j.model))
  t('模型验证准确率 > baseline', j.model && j.baseline && j.model.valAccuracy > j.baseline.valAccuracy, JSON.stringify({ model: j.model, baseline: j.baseline }))
  t('模型在可分语料上 >= 0.9', j.model && j.model.valAccuracy >= 0.9, JSON.stringify(j.model))
  t('训练集准确率是数字', j.model && typeof j.model.trainAccuracy === 'number', JSON.stringify(j.model))

  // 规则基线（M4 上线门禁用）：goal → 多数 action
  t('规则基线字段存在', j.ruleBaseline && typeof j.ruleBaseline.valAccuracy === 'number', JSON.stringify(j.ruleBaseline))
  t('规则基线口径 = goal→动作', j.ruleBaseline && j.ruleBaseline.basis === 'goal→majority action (train)', JSON.stringify(j.ruleBaseline))
  t('宏指标字段存在', typeof j.model.macroF1 === 'number' && typeof j.ruleBaseline.macroF1 === 'number', JSON.stringify({ model: j.model, rule: j.ruleBaseline }))
  t('门禁口径 = macroF1', j.gate && j.gate.basis === 'macroF1', JSON.stringify(j.gate))

  // 按标签分组准确率
  t('分组准确率含 EAT 与 WANDER', !!(j.perLabel && j.perLabel.EAT && j.perLabel.WANDER), JSON.stringify(j.perLabel))
  t('EAT 组验证样本 = 10', j.perLabel && j.perLabel.EAT && j.perLabel.EAT.total === 10, JSON.stringify(j.perLabel && j.perLabel.EAT))
  t('WANDER 组验证样本 = 10', j.perLabel && j.perLabel.WANDER && j.perLabel.WANDER.total === 10, JSON.stringify(j.perLabel && j.perLabel.WANDER))
  t('分组字段含 total/correct/accuracy',
    j.perLabel && Object.values(j.perLabel).every((g) => typeof g.total === 'number' && typeof g.correct === 'number' && 'accuracy' in g),
    JSON.stringify(j.perLabel))
}

// --split 0.5：同样按时间切，训练 50 / 验证 50
const r2 = run(['--dir', traceDir, '--json', '--split', '0.5'])
const j2 = parseOut(r2)
t('--split 0.5 能跑', r2.code === 0, r2.err.slice(0, 200))
t('--split 0.5：训练 50 / 验证 50', j2 && j2.train === 50 && j2.val === 50, JSON.stringify(j2 && { train: j2.train, val: j2.val }))
t('--split 0.5 仍按时间切（无泄漏）', j2 && j2.time && j2.time.valMinGteTrainMax === true, JSON.stringify(j2 && j2.time))

// --out <目录>：写 metrics.json，内容与 --json 一致
const r3 = run(['--dir', traceDir, '--json', '--out', outDir])
const j3 = parseOut(r3)
const metricsFile = path.join(outDir, 'metrics.json')
t('--out 能跑', r3.code === 0, r3.err.slice(0, 200))
t('--out 写 metrics.json', fs.existsSync(metricsFile))
if (fs.existsSync(metricsFile)) {
  let m = null
  try {
    m = JSON.parse(fs.readFileSync(metricsFile, 'utf8'))
  } catch {}
  t('metrics.json 是合法 JSON', m !== null)
  t('metrics.json 与 stdout 口径一致',
    m && j3 && m.samples === j3.samples && m.train === j3.train && m.val === j3.val &&
    m.model.valAccuracy === j3.model.valAccuracy,
    JSON.stringify(m && { samples: m.samples, train: m.train, val: m.val }))
  t('metrics.json 记录输出路径', m && typeof m.out === 'string' && m.out.endsWith('metrics.json'), m && m.out)
}

// --policy-out <文件>：导出可重放的策略（weights/mins/maxs/classes/featureKeys）
const policyFile = path.join(tmp, 'policy.json')
const r6 = run(['--dir', traceDir, '--json', '--policy-out', policyFile])
const j6 = parseOut(r6)
t('--policy-out 能跑', r6.code === 0, r6.err.slice(0, 200))
t('--policy-out 写策略文件', fs.existsSync(policyFile))
if (fs.existsSync(policyFile)) {
  let p = null
  try {
    p = JSON.parse(fs.readFileSync(policyFile, 'utf8'))
  } catch {}
  t('策略 JSON 合法', p !== null)
  t('策略维度自洽',
    p && Array.isArray(p.classes) && Array.isArray(p.weights) &&
    p.weights.length === p.classes.length * (p.featureKeys.length + 1),
    JSON.stringify(p && { classes: p.classes.length, features: p.featureKeys.length, weights: p.weights.length }))
  t('策略带 metrics/gate', p && p.metrics && typeof p.metrics.macroF1 === 'number' &&
    p.gate && p.gate.basis === 'macroF1', JSON.stringify(p && { metrics: p.metrics, gate: p.gate }))
  t('策略与本次 metrics 一致', p && j6 && p.metrics.valAccuracy === j6.model.valAccuracy)
}

// 无数据：退出码 1
const r4 = run(['--dir', emptyDir, '--json'])
t('无数据目录退出码 = 1', r4.code === 1, `code=${r4.code} ${r4.err.slice(0, 120)}`)
const r5 = run(['--dir', path.join(tmp, 'does-not-exist'), '--json'])
t('目录不存在退出码 = 1', r5.code === 1, `code=${r5.code} ${r5.err.slice(0, 120)}`)

fs.rmSync(tmp, { recursive: true, force: true })
console.log(`\n  trace-train: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
