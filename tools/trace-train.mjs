#!/usr/bin/env node
/**
 * trace-train —— 用策略语料（docs/TRACE.md）训练"情境 → 动作"单步分类器。
 *
 * 这是 P5 学习闭环的第二步：trace-dataset 产出样本；这里把"状态 → 动作"学成一个可比的模型，
 * 用**按时间切分的验证集**回答"她现在的规则，比多数类基线好多少"。
 *
 * 用法：
 *   node tools/trace-train.mjs [--dir <目录>] [--split 0.8] [--epochs 200] [--lr 0.05]
 *                              [--class-weighted] [--goal-weighted] [--filter-goals a,b] [--fail-if-worse]
 *                              [--seed 42] [--json] [--out <目录>]
 *
 * 口径（配对逻辑与 tools/trace-dataset.mjs 一致）：
 *   · decision（有 feature）→ 之后第一条"同日标/同动作"的 result 配成一个样本；
 *   · 标签 = 配对样本的 action（缺失回退 goal）；
 *   · 特征 = feature 里的**数值键**（布尔/字符串不参与），缺失补 0；
 *   · 按时间排序后切分：前 --split 训练、其余验证（**不随机切**）；
 *   · 归一化只用训练集 min/max（验证集按同一组 min/max 缩放，超出范围截到 0..1）；
 *   · 训练集里恒定的特征丢弃（归一化后恒为 0、权重永不更新，等价且省算力）；
 *   · 类别数上限 10：取训练集出现最多的 10 个标签，其余样本排除并计数。
 *
 * 模型：多项逻辑回归（softmax + 逐样本 SGD），固定种子 42（用于每轮洗牌）。
 *
 * 输出：多数类 baseline 验证准确率、模型验证准确率、按标签分组准确率、
 *       样本/训练/验证/特征/类别数。--json 输出结构化结果；
 *       --out <目录> 时写 <目录>/metrics.json（**默认不写盘**）。
 *
 * 退出码：0 正常；1 没有可用样本（或切分后某一侧为空）；2 参数/目录错误。
 */

import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

function die(msg, code = 2) {
  console.error(`❌ ${msg}`)
  process.exit(code)
}

function numArg(name, def) {
  const v = arg(name, def)
  if (v === true) die(`--${name} 需要一个参数`)
  return Number(v)
}

function strArg(name, def) {
  const v = arg(name, def)
  if (v === true) die(`--${name} 需要一个参数`)
  return String(v)
}

function r4(x) {
  return typeof x === 'number' && Number.isFinite(x) ? Math.round(x * 10000) / 10000 : null
}

const dir = strArg('dir', path.join(ROOT, '.data', 'trace'))
const asJson = process.argv.includes('--json')
const failIfWorse = process.argv.includes('--fail-if-worse')
const classWeighted = process.argv.includes('--class-weighted')
const goalWeighted = process.argv.includes('--goal-weighted')
const hybridGoals = new Set(String(arg('hybrid-goals', 'survive')).split(',').map((s) => s.trim()).filter(Boolean))
const filterGoals = arg('filter-goals', null) === null ? null
  : new Set(String(arg('filter-goals', '')).split(',').map((s) => s.trim()).filter(Boolean))
const policyOut = arg('policy-out', null) === null ? null : strArg('policy-out', null)
const outDir = arg('out', null) === null ? null : strArg('out', null)

const split = numArg('split', 0.8)
if (!Number.isFinite(split) || split <= 0 || split >= 1) die(`--split 必须在 (0,1) 之间，收到 ${arg('split', 0.8)}`)
const epochs = Math.floor(numArg('epochs', 200))
if (!Number.isFinite(epochs) || epochs < 1) die('--epochs 必须 >= 1')
const lr = numArg('lr', 0.05)
if (!Number.isFinite(lr) || lr <= 0) die('--lr 必须 > 0')
const seed = Math.floor(numArg('seed', 42))
if (!Number.isFinite(seed)) die('--seed 必须是整数')

// ---------------------------------------------------------------- 读语料

function listJsonl(d) {
  if (!fs.existsSync(d)) return []
  const out = []
  for (const f of fs.readdirSync(d).sort()) {
    const full = path.join(d, f)
    if (fs.statSync(full).isDirectory()) out.push(...listJsonl(full))
    else if (f.endsWith('.jsonl')) out.push(full)
  }
  return out.sort()
}

const files = listJsonl(dir)
if (!files.length) die(`${dir} 下没有 .jsonl（先开 debug.trace 跑一会儿，或检查 --dir）`, 1)

const rows = []
let bad = 0
for (const f of files) {
  for (const line of fs.readFileSync(f, 'utf8').split('\n')) {
    if (!line.trim()) continue
    try {
      rows.push(JSON.parse(line))
    } catch {
      bad++
    }
  }
}

// ---------------------------------------------------------------- 配对（与 trace-dataset 同口径）

const paired = []
let pending = null
let unpaired = 0
let noFeature = 0

for (const r of rows) {
  if (r.k === 'decision') {
    if (pending) unpaired++
    if (!r.feature) {
      noFeature++
      pending = null
    } else {
      pending = r
    }
  } else if (r.k === 'result' && pending) {
    const sameGoal = !r.goal || !pending.goal || r.goal === pending.goal
    const sameAction = !r.action || !pending.action || r.action === pending.action
    if (sameGoal && sameAction) {
      const label = pending.action || r.action || pending.goal || r.goal
      if (label) paired.push({ t: Number.isFinite(pending.t) ? pending.t : 0,
        label: String(label), goal: pending.goal || r.goal || null, feature: pending.feature })
      else unpaired++
      pending = null
    } else {
      unpaired++
      pending = null
    }
  }
}
if (pending) unpaired++

if (!paired.length) die(`${dir} 里没有可配对的决策样本（decision.feature + 同日标/动作的 result）`, 1)

// 可选：只保留某些 goal（做"专职 survive 策略"实验）
if (filterGoals && filterGoals.size > 0) {
  const before = paired.length
  for (let i = paired.length - 1; i >= 0; i--) {
    if (!filterGoals.has(paired[i].goal || '(none)')) paired.splice(i, 1)
  }
  console.error('filter-goals: ' + before + ' -> ' + paired.length)
}

// 时间切分：先按 t 升序（显式排序，不依赖分片文件名），再按比例切；绝不随机切。
paired.sort((a, b) => a.t - b.t)
const nAll = paired.length
const nTrainRaw = Math.floor(nAll * split)
if (nTrainRaw < 1 || nAll - nTrainRaw < 1) die(`配对样本只有 ${nAll} 条，按 --split=${split} 切不出训练/验证两侧`, 1)
const trainRaw = paired.slice(0, nTrainRaw)
const valRaw = paired.slice(nTrainRaw)

// ---------------------------------------------------------------- 标签 / 特征

const MAX_CLASSES = 10
const trainCounts = new Map()
for (const s of trainRaw) trainCounts.set(s.label, (trainCounts.get(s.label) || 0) + 1)
const ranked = [...trainCounts.entries()].sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0))
const classLabels = ranked.slice(0, MAX_CLASSES).map((e) => e[0])
const classIndex = new Map(classLabels.map((l, i) => [l, i]))

const excluded = { train: 0, val: 0, labels: new Set() }
function keep(list, which) {
  const out = []
  for (const s of list) {
    if (classIndex.has(s.label)) out.push(s)
    else {
      excluded[which]++
      excluded.labels.add(s.label)
    }
  }
  return out
}
const train = keep(trainRaw, 'train')
const val = keep(valRaw, 'val')
const excludedTotal = excluded.train + excluded.val
if (!train.length) die('训练集在类别上限裁剪后为空', 1)
if (!val.length) die('验证集在类别上限裁剪后为空，无法算准确率（可用更小的 --split 或更完整语料）', 1)

// 数值特征键：只取 feature 里的数字（布尔/字符串不参与）；非有限数按缺失补 0。
const featureKeySet = new Set()
for (const s of train) {
  for (const [k, v] of Object.entries(s.feature || {})) {
    if (typeof v === 'number') featureKeySet.add(k)
  }
}
const featureKeys = [...featureKeySet].sort()
const nRaw = featureKeys.length

const num = (feature, k) => {
  const v = feature ? feature[k] : undefined
  return typeof v === 'number' && Number.isFinite(v) ? v : 0
}

const nT = train.length
const nV = val.length
const rawTrain = new Float64Array(nT * nRaw)
const mins = new Float64Array(nRaw).fill(Infinity)
const maxs = new Float64Array(nRaw).fill(-Infinity)
for (let i = 0; i < nT; i++) {
  for (let j = 0; j < nRaw; j++) {
    const v = num(train[i].feature, featureKeys[j])
    rawTrain[i * nRaw + j] = v
    if (v < mins[j]) mins[j] = v
    if (v > maxs[j]) maxs[j] = v
  }
}

// 训练集恒定的特征归一化后恒为 0，权重永远不会更新 → 丢弃（结果不变，省算力）。
const keepIdx = []
const constantFeatures = []
for (let j = 0; j < nRaw; j++) {
  if (maxs[j] > mins[j]) keepIdx.push(j)
  else constantFeatures.push(featureKeys[j])
}
const F = keepIdx.length
const D = F + 1
const C = classLabels.length

const normalize = (v, j) => {
  const span = maxs[j] - mins[j]
  if (!(span > 0)) return 0
  const x = (v - mins[j]) / span
  return x < 0 ? 0 : x > 1 ? 1 : x
}

function buildMatrix(list) {
  const m = new Float64Array(list.length * F)
  for (let i = 0; i < list.length; i++) {
    for (let f = 0; f < F; f++) {
      const j = keepIdx[f]
      m[i * F + f] = normalize(num(list[i].feature, featureKeys[j]), j)
    }
  }
  return m
}
const trainX = buildMatrix(train)
const valX = buildMatrix(val)
const yTrain = Int32Array.from(train.map((s) => classIndex.get(s.label)))
const yVal = Int32Array.from(val.map((s) => classIndex.get(s.label)))

// ---------------------------------------------------------------- 模型：softmax + 逐样本 SGD

function mulberry32(a) {
  return function () {
    a |= 0
    a = (a + 0x6d2b79f5) | 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

const rand = mulberry32(seed)
const W = new Float64Array(C * D) // 零初始化；偏置项是 W[c*D+0]，对应 x[0]=1
const order = new Int32Array(nT)
for (let i = 0; i < nT; i++) order[i] = i
const classWeight = new Float64Array(C).fill(1)
if (classWeighted) {
  const counts = new Float64Array(C)
  for (let i = 0; i < nT; i++) counts[yTrain[i]]++
  for (let c = 0; c < C; c++) {
    if (counts[c] > 0) classWeight[c] = Math.min(5, nT / (C * counts[c]))
  }
}
const goalWeight = new Map()
if (goalWeighted) {
  const goals = new Map()
  for (const s of train) goals.set(s.goal || '(none)', (goals.get(s.goal || '(none)') || 0) + 1)
  for (const [g, c] of goals) goalWeight.set(g, Math.min(5, nT / (goals.size * c)))
}
const sampleWeight = new Float64Array(nT).fill(1)
for (let i = 0; i < nT; i++) {
  const g = train[i].goal || '(none)'
  if (goalWeight.has(g)) sampleWeight[i] = goalWeight.get(g)
}
const x = new Float64Array(D)
const logits = new Float64Array(C)
const probs = new Float64Array(C)

const t0 = Date.now()
for (let ep = 0; ep < epochs; ep++) {
  for (let i = nT - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1))
    const tmp = order[i]
    order[i] = order[j]
    order[j] = tmp
  }
  for (let oi = 0; oi < nT; oi++) {
    const i = order[oi]
    x[0] = 1
    const base = i * F
    for (let f = 0; f < F; f++) x[f + 1] = trainX[base + f]

    let mx = -Infinity
    for (let c = 0; c < C; c++) {
      const wb = c * D
      let s = 0
      for (let d = 0; d < D; d++) s += W[wb + d] * x[d]
      logits[c] = s
      if (s > mx) mx = s
    }
    let sum = 0
    for (let c = 0; c < C; c++) {
      const e = Math.exp(logits[c] - mx)
      probs[c] = e
      sum += e
    }
    const inv = 1 / sum
    const y = yTrain[i]
    for (let c = 0; c < C; c++) {
      const g = probs[c] * inv - (c === y ? 1 : 0)
      if (g === 0) continue
      const step = lr * g * classWeight[y] * sampleWeight[i]
      const wb = c * D
      for (let d = 0; d < D; d++) W[wb + d] -= step * x[d]
    }
  }
}
const trainMs = Date.now() - t0

function predict(matrix, n) {
  const out = new Int32Array(n)
  const z = new Float64Array(C)
  for (let i = 0; i < n; i++) {
    const base = i * F
    let best = 0
    for (let c = 0; c < C; c++) {
      const wb = c * D
      let s = W[wb] // 偏置项，x[0]=1
      for (let f = 0; f < F; f++) s += W[wb + 1 + f] * matrix[base + f]
      z[c] = s
      if (s > z[best]) best = c
    }
    out[i] = best
  }
  return out
}

function accuracy(matrix, y) {
  const pred = predict(matrix, y.length)
  let hit = 0
  for (let i = 0; i < y.length; i++) if (pred[i] === y[i]) hit++
  return { accuracy: y.length ? hit / y.length : null, pred }
}

const trainEval = accuracy(trainX, yTrain)
const valEval = accuracy(valX, yVal)
const modelTrainAcc = trainEval.accuracy
const modelValAcc = valEval.accuracy
let modelValHits = 0
for (let i = 0; i < yVal.length; i++) if (valEval.pred[i] === yVal[i]) modelValHits++

// 多数类 baseline：训练集里最多的标签，在验证集上的准确率。
const baselineLabel = classLabels[0]
let baselineHit = 0
for (let i = 0; i < yVal.length; i++) if (yVal[i] === 0) baselineHit++
const baselineValAcc = yVal.length ? baselineHit / yVal.length : null

// 规则基线（用于 M4 的"不劣于规则"门禁）：训练集里 goal → 多数 action；验证集按自己的 goal 预测。
const goalActionCounts = new Map()
for (const s of train) {
  if (!s.goal) continue
  if (!goalActionCounts.has(s.goal)) goalActionCounts.set(s.goal, new Map())
  const m = goalActionCounts.get(s.goal)
  m.set(s.label, (m.get(s.label) || 0) + 1)
}
const goalMajority = new Map()
for (const [g, m] of goalActionCounts) {
  let best = baselineLabel
  let bestN = -1
  for (const [a, n] of [...m.entries()].sort()) {
    if (n > bestN) { best = a; bestN = n }
  }
  goalMajority.set(g, best)
}
let ruleHits = 0
const rulePred = new Int32Array(nV)
for (let i = 0; i < nV; i++) {
  const g = val[i].goal
  const predLabel = g && goalMajority.has(g) ? goalMajority.get(g) : baselineLabel
  const predIdx = classIndex.has(predLabel) ? classIndex.get(predLabel) : 0
  rulePred[i] = predIdx
  if (predIdx === yVal[i]) ruleHits++
}
const ruleValAcc = nV ? ruleHits / nV : null

// 宏指标：每类 recall/precision/F1，再取平均（类别极不均衡时比 accuracy 有意义）
function macroMetrics(y, pred) {
  const tp = new Float64Array(C), fp = new Float64Array(C), fn = new Float64Array(C)
  for (let i = 0; i < y.length; i++) {
    if (pred[i] === y[i]) tp[y[i]]++
    else { fp[pred[i]]++; fn[y[i]]++ }
  }
  const perClass = []
  let recallSum = 0, f1Sum = 0, classesSeen = 0
  for (let c = 0; c < C; c++) {
    const support = tp[c] + fn[c]
    const prec = tp[c] + fp[c] > 0 ? tp[c] / (tp[c] + fp[c]) : 0
    const rec = support > 0 ? tp[c] / support : 0
    const f1 = prec + rec > 0 ? 2 * prec * rec / (prec + rec) : 0
    perClass.push({ label: classLabels[c], support, precision: r4(prec), recall: r4(rec), f1: r4(f1) })
    if (support > 0) { recallSum += rec; f1Sum += f1; classesSeen++ }
  }
  return {
    perClass,
    balancedAccuracy: classesSeen ? recallSum / classesSeen : null,
    macroF1: classesSeen ? f1Sum / classesSeen : null,
  }
}
const modelMacro = macroMetrics(yVal, valEval.pred)
const ruleMacro = macroMetrics(yVal, rulePred)

// 混合门禁：只在 hybridGoals 里的目标用模型，其余沿用规则
const hybridPred = new Int32Array(nV)
for (let i = 0; i < nV; i++) {
  hybridPred[i] = hybridGoals.has(val[i].goal) ? valEval.pred[i] : rulePred[i]
}
const hybridMacro = macroMetrics(yVal, hybridPred)
let hybridHits = 0
for (let i = 0; i < nV; i++) if (hybridPred[i] === yVal[i]) hybridHits++
const hybridAcc = nV ? hybridHits / nV : null

// 按 goal 拆分：模型 vs 规则各自在哪些目标上输/赢（M4 类别不均衡的诊断）
const perGoal = {}
for (let i = 0; i < nV; i++) {
  const g = val[i].goal || '(none)'
  const o = perGoal[g] || (perGoal[g] = { total: 0, modelHits: 0, ruleHits: 0 })
  o.total++
  if (valEval.pred[i] === yVal[i]) o.modelHits++
  if (rulePred[i] === yVal[i]) o.ruleHits++
}
for (const o of Object.values(perGoal)) {
  o.modelAcc = o.total ? o.modelHits / o.total : null
  o.ruleAcc = o.total ? o.ruleHits / o.total : null
  o.gap = o.modelAcc - o.ruleAcc
}
const worseThanRule = ruleMacro.macroF1 !== null && modelMacro.macroF1 !== null
  && modelMacro.macroF1 < ruleMacro.macroF1

// 按标签分组准确率（验证集里实际出现的样本数；训练才有、验证没出现的记 total 0 / accuracy null）。
const perLabel = {}
for (let c = 0; c < C; c++) perLabel[classLabels[c]] = { total: 0, correct: 0, accuracy: null }
for (let i = 0; i < yVal.length; i++) {
  const g = perLabel[classLabels[yVal[i]]]
  g.total++
  if (valEval.pred[i] === yVal[i]) g.correct++
}
for (const k of Object.keys(perLabel)) {
  const g = perLabel[k]
  g.accuracy = g.total > 0 ? r4(g.correct / g.total) : null
}

let trainMaxT = -Infinity
for (const s of train) if (s.t > trainMaxT) trainMaxT = s.t
let valMinT = Infinity
for (const s of val) if (s.t < valMinT) valMinT = s.t

const payload = {
  dir,
  files: files.length,
  rows: rows.length,
  badRows: bad,
  pairedSamples: paired.length,
  unpaired,
  decisionsWithoutFeature: noFeature,
  split,
  samples: paired.length,
  used: nT + nV,
  excludedSamples: excludedTotal,
  excludedLabels: [...excluded.labels].sort(),
  train: nT,
  val: nV,
  features: F,
  featureKeys,
  constantFeatures,
  classCount: C,
  classes: classLabels,
  baseline: { label: baselineLabel, valAccuracy: r4(baselineValAcc) },
  ruleBaseline: { basis: 'goal→majority action (train)', valAccuracy: r4(ruleValAcc),
    macroF1: r4(ruleMacro.macroF1), balancedAccuracy: r4(ruleMacro.balancedAccuracy) },
  gate: { failIfWorse: failIfWorse, worseThanRule: worseThanRule, onlineAllowed: !worseThanRule,
    basis: 'macroF1' },
  classWeighted: classWeighted,
  filterGoals: filterGoals ? [...filterGoals] : null,
  goalWeighted: goalWeighted,
  hybrid: { goals: [...hybridGoals], valAccuracy: r4(hybridAcc),
    macroF1: r4(hybridMacro.macroF1), balancedAccuracy: r4(hybridMacro.balancedAccuracy) },
  hybridAllowed: hybridMacro.macroF1 !== null && ruleMacro.macroF1 !== null
    && hybridMacro.macroF1 >= ruleMacro.macroF1,
  perGoal: perGoal,
  modelPerClass: modelMacro.perClass,
  rulePerClass: ruleMacro.perClass,
  model: { trainAccuracy: r4(modelTrainAcc), valAccuracy: r4(modelValAcc),
    macroF1: r4(modelMacro.macroF1), balancedAccuracy: r4(modelMacro.balancedAccuracy) },
  perLabel,
  time: { trainMax: trainMaxT, valMin: valMinT, valMinGteTrainMax: valMinT >= trainMaxT },
  seed,
  epochs,
  lr,
  trainMs,
}

if (policyOut) {
  const pf = path.resolve(policyOut)
  fs.mkdirSync(path.dirname(pf), { recursive: true })
  fs.writeFileSync(pf, JSON.stringify({
    v: 1,
    createdAt: new Date().toISOString(),
    featureKeys: keepIdx.map((j) => featureKeys[j]),
    mins: keepIdx.map((j) => mins[j]),
    maxs: keepIdx.map((j) => maxs[j]),
    classes: classLabels,
    weights: Array.from(W),
    dims: D,
    classCount: C,
    metrics: {
      valAccuracy: r4(modelValAcc),
      macroF1: r4(modelMacro.macroF1),
      balancedAccuracy: r4(modelMacro.balancedAccuracy),
      ruleMacroF1: r4(ruleMacro.macroF1),
    },
    gate: { basis: 'macroF1', onlineAllowed: !worseThanRule },
  }, null, 2) + '\n', 'utf8')
  console.error('✅ 策略已写 ' + pf)
}

if (outDir) {
  const full = path.resolve(outDir)
  fs.mkdirSync(full, { recursive: true })
  const file = path.join(full, 'metrics.json')
  payload.out = file
  fs.writeFileSync(file, JSON.stringify(payload, null, 2) + '\n', 'utf8')
}

if (asJson) {
  console.log(JSON.stringify(payload, null, 2))
  process.exit(failIfWorse && worseThanRule ? 3 : 0)
}

// ---------------------------------------------------------------- 人读输出

const pct = (x) => (typeof x === 'number' ? (x * 100).toFixed(1) + '%' : '-')
console.log(`\n📂 ${dir}`)
console.log(`   文件 ${files.length} · 行 ${rows.length}（坏行 ${bad}）`)
console.log(`   配对样本 ${paired.length} · 入模型 ${nT + nV}` +
  (excludedTotal ? `（类别上限 ${MAX_CLASSES} 排除 ${excludedTotal}：${[...excluded.labels].sort().join(' ')}）` : ''))
console.log(`   时间切分 ${(split * 100).toFixed(0)}% / ${((1 - split) * 100).toFixed(0)}%：` +
  `训练 ${nT} · 验证 ${nV}（验证集 t >= 训练集最大 t：${valMinT >= trainMaxT ? '是' : '否'}）`)
console.log(`   特征：${featureKeys.length} 个数值键 → ${F} 个可变特征` +
  (constantFeatures.length ? `（常量丢弃 ${constantFeatures.length}：${constantFeatures.join(' ')}）` : ''))
console.log(`   类别 ${C}：${classLabels.join(' ')}`)

console.log('\n== 验证准确率 ==')
console.log(`   baseline（${baselineLabel}）  ${pct(baselineValAcc)}（${baselineHit}/${nV}）`)
console.log(`   规则（goal→动作）        ${pct(ruleValAcc)}（${ruleHits}/${nV}）` +
  ` · macroF1 ${pct(ruleMacro.macroF1)} · 平衡准确率 ${pct(ruleMacro.balancedAccuracy)}`)
console.log(`   模型（softmax+SGD）      ${pct(modelValAcc)}（${modelValHits}/${nV}）` +
  ` · 训练集 ${pct(modelTrainAcc)}` +
  ` · macroF1 ${pct(modelMacro.macroF1)} · 平衡准确率 ${pct(modelMacro.balancedAccuracy)}`)
console.log(`   训练 ${epochs} epochs · lr=${lr} · seed=${seed} · ${trainMs}ms`)

if (worseThanRule) {
  console.log('\n⚠ 模型 macroF1 低于规则基线（goal→动作）：按 M4 门禁不允许上线')
}

console.log('\n== 混合门禁（' + [...hybridGoals].join(',') + ' 用模型，其余用规则） ==')
console.log('   混合   ' + pct(hybridAcc) + ' · macroF1 ' + pct(hybridMacro.macroF1)
  + ' · 平衡准确率 ' + pct(hybridMacro.balancedAccuracy)
  + ' · ' + (hybridMacro.macroF1 !== null && ruleMacro.macroF1 !== null
    && hybridMacro.macroF1 >= ruleMacro.macroF1 ? '✅ 不劣于规则' : '❌ 仍劣于规则'))
const goalRows = Object.entries(perGoal)
  .filter(([, o]) => o.total >= 30)
  .sort((a, b) => a[1].gap - b[1].gap)
  .slice(0, 8)
console.log('\n== 按目标（模型 vs 规则，验证集） ==')
for (const [g, o] of goalRows) {
  console.log('   ' + g.padEnd(14) + String(o.total).padStart(5)
    + '  模型 ' + pct(o.modelAcc) + '  规则 ' + pct(o.ruleAcc)
    + '  差 ' + ((o.gap >= 0 ? '+' : '') + (o.gap * 100).toFixed(1) + '%'))
}
console.log('\n== 按标签（验证集） ==')
const ordered = classLabels
  .map((l) => [l, perLabel[l]])
  .sort((a, b) => b[1].total - a[1].total || (a[0] < b[0] ? -1 : 1))
for (const [label, g] of ordered) {
  console.log(`   ${label.padEnd(16)} ${String(g.total).padStart(5)}  ${pct(g.accuracy)}` +
    (g.total ? `（${g.correct}/${g.total}）` : '（验证集无样本）'))
}
if (payload.out) console.log(`\n✅ 已写 ${payload.out}`)
console.log('')
process.exit(failIfWorse && worseThanRule ? 3 : 0)
