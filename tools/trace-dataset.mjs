#!/usr/bin/env node
/**
 * trace-dataset —— 把策略语料（docs/TRACE.md）导成"状态 → 动作 → 结果"样本。
 *
 * 这是 P5 学习闭环的最小落地：先有**可复现的数据集**，再谈训练/行为克隆。
 *
 * 用法：
 *   node tools/trace-dataset.mjs [--dir <目录>] [--out <file.jsonl>] [--json] [--last-min N]
 *
 * 输出：
 *   · 不写文件时只打印统计（样本数/动作分布/成功失败/night 占比/未配对决策）
 *   · --out 时写 JSONL，每行：
 *     {"t":..,"state":{feature...},"goal":..,"action":..,"rule":..,"basis":..,
 *      "night":bool,"result":{"ok":..,"reason":..,"moved":..,"arrived":..,"tookMs":..}}
 *
 * 只读语料；除 --out 指定的文件外不写任何东西。
 */

import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.join(path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')), '..')

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const dir = String(arg('dir', path.join(ROOT, '.data', 'trace')))
const out = arg('out', null) && String(arg('out'))
const asJson = process.argv.includes('--json')
const lastMin = Number(arg('last-min', 0)) || 0

function listJsonl(d) {
  if (!fs.existsSync(d)) return []
  const outf = []
  for (const f of fs.readdirSync(d)) {
    const full = path.join(d, f)
    if (fs.statSync(full).isDirectory()) outf.push(...listJsonl(full))
    else if (f.endsWith('.jsonl')) outf.push(full)
  }
  return outf.sort()
}

const files = listJsonl(dir)
if (!files.length) {
  console.error(`❌ ${dir} 下没有 .jsonl`)
  process.exit(1)
}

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
if (lastMin > 0 && rows.length) {
  const maxT = rows[rows.length - 1].t || 0
  const from = maxT - lastMin * 60_000
  for (let i = rows.length - 1; i >= 0; i--) if ((rows[i].t || 0) < from) rows.splice(i, 1)
}

const samples = []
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
      samples.push({
        t: pending.t,
        state: pending.feature,
        goal: pending.goal,
        action: pending.action,
        rule: pending.rule || null,
        basis: pending.basis || null,
        night: pending.feature.isNight === true,
        result: {
          ok: r.ok === true,
          reason: r.reason || null,
          moved: typeof r.moved === 'number' ? r.moved : null,
          arrived: r.arrived === true,
          tookMs: typeof r.tookMs === 'number' ? r.tookMs : null,
        },
      })
      pending = null
    } else {
      unpaired++
      pending = null
    }
  }
}
if (pending) unpaired++

const ok = samples.filter((s) => s.result.ok).length
const byAction = {}
const byGoal = {}
const featureKeys = new Set()
for (const s of samples) {
  byAction[s.action || '?'] = (byAction[s.action || '?'] || 0) + 1
  byGoal[s.goal || '?'] = (byGoal[s.goal || '?'] || 0) + 1
  for (const k of Object.keys(s.state)) featureKeys.add(k)
}

const summary = {
  dir,
  files: files.length,
  rows: rows.length,
  badRows: bad,
  samples: samples.length,
  labeledOk: ok,
  labeledFail: samples.length - ok,
  okRatio: samples.length ? +(ok / samples.length).toFixed(3) : 0,
  unpaired,
  decisionsWithoutFeature: noFeature,
  nightSamples: samples.filter((s) => s.night).length,
  actions: Object.fromEntries(Object.entries(byAction).sort((a, b) => b[1] - a[1])),
  goals: Object.fromEntries(Object.entries(byGoal).sort((a, b) => b[1] - a[1])),
  featureKeys: [...featureKeys].sort(),
}

if (out) {
  const full = path.resolve(out)
  fs.mkdirSync(path.dirname(full), { recursive: true })
  fs.writeFileSync(full, samples.map((s) => JSON.stringify(s)).join('\n') + '\n', 'utf8')
  summary.out = full
}

if (asJson) {
  console.log(JSON.stringify(summary, null, 2))
  process.exit(0)
}

console.log(`\n📂 ${dir}`)
console.log(`   文件 ${files.length} · 行 ${rows.length}（坏行 ${bad}）`)
console.log(`   样本 ${samples.length}（ok ${ok} / fail ${samples.length - ok}` +
            ` · ok率 ${(summary.okRatio * 100).toFixed(1)}%）`)
console.log(`   未配对决策 ${unpaired} · 无 feature 决策 ${noFeature}` +
            ` · 夜里样本 ${summary.nightSamples}`)
console.log('\n== 动作分布 ==')
for (const [a, n] of Object.entries(summary.actions).slice(0, 12)) {
  console.log(`   ${a.padEnd(10)} ${String(n).padStart(6)}`)
}
console.log('\n== 目标分布 ==')
for (const [g, n] of Object.entries(summary.goals).slice(0, 12)) {
  console.log(`   ${g.padEnd(14)} ${String(n).padStart(6)}`)
}
console.log(`\n== 状态特征（${summary.featureKeys.length} 个） ==`)
console.log('   ' + summary.featureKeys.join(' '))
if (out) console.log(`\n✅ 已写 ${summary.out}`)
console.log('')
