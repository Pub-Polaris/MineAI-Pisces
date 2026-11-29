#!/usr/bin/env node
/**
 * trace-stats —— 读策略语料（docs/TRACE.md），出第一层统计。
 *
 * 用法：
 *   node tools/trace-stats.mjs [--dir <目录>] [--limit N]
 *
 * 只读文件，不写。没数据直接退出码 1（不假装成功）。
 *
 * 输出解决的问题：
 *   · 她这半天在干什么（goal 分布）
 *   · 哪些动作老失败（失败原因 Top）
 *   · 有多少决策真的用了知识/动机（basis 分布）
 *   · 决策到结果要多久（看有没有卡）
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
const limit = Number(arg('limit', 8)) || 8
const lastMin = Number(arg('last-min', 0)) || 0

function listJsonl(d) {
  if (!fs.existsSync(d)) return []
  const out = []
  for (const f of fs.readdirSync(d)) {
    const full = path.join(d, f)
    if (fs.statSync(full).isDirectory()) out.push(...listJsonl(full))
    else if (f.endsWith('.jsonl')) out.push(full)
  }
  return out.sort()
}

const files = listJsonl(dir)
if (!files.length) {
  console.error(`❌ ${dir} 下没有 .jsonl（先开 debug.trace 跑一会儿，或检查 --dir）`)
  process.exit(1)
}

const rows = []
let bad = 0
for (const f of files) {
  const text = fs.readFileSync(f, 'utf8')
  for (const line of text.split('\n')) {
    if (!line.trim()) continue
    try {
      rows.push(JSON.parse(line))
    } catch {
      bad++
    }
  }
}

// 只看最近 N 分钟（多个分片混在一起时，用窗口看当前行为）
if (lastMin > 0 && rows.length) {
  const maxT = rows[rows.length - 1].t || 0
  const from = maxT - lastMin * 60_000
  for (let i = rows.length - 1; i >= 0; i--) if ((rows[i].t || 0) < from) rows.splice(i, 1)
}

const byKind = {}
const goals = {}
const basis = {}
const okByGoal = {}
const arrivedByGoal = {}
const movedByGoal = {}
const failReasons = {}
const actionByGoal = {}
const took = []
let dropped = 0

// decision 与 result 配对：result 没有 goal 关联 id，用「最近一条 decision」近似
let lastDecision = null
for (const r of rows) {
  byKind[r.k] = (byKind[r.k] || 0) + 1
  if (r.k === 'decision') {
    lastDecision = r
    goals[r.goal] = (goals[r.goal] || 0) + 1
    basis[r.basis || 'unknown'] = (basis[r.basis || 'unknown'] || 0) + 1
    if (r.action) actionByGoal[r.goal] = r.action
  } else if (r.k === 'result') {
    const g = r.goal || (lastDecision && lastDecision.goal) || 'unknown'
    okByGoal[g] = okByGoal[g] || { ok: 0, fail: 0, arrived: 0, movedSum: 0, movedN: 0 }
    if (r.ok) okByGoal[g].ok++
    else {
      okByGoal[g].fail++
      const reason = r.reason || 'unknown'
      failReasons[reason] = (failReasons[reason] || 0) + 1
    }
    if (r.arrived === true) okByGoal[g].arrived++
    if (typeof r.moved === 'number') {
      okByGoal[g].movedSum += r.moved
      okByGoal[g].movedN++
    }
    if (typeof r.tookMs === 'number') took.push(r.tookMs)
  } else if (r.k === 'beat' && typeof r.dropped === 'number') {
    dropped = Math.max(dropped, r.dropped)
  }
}

function top(obj, n = limit) {
  return Object.entries(obj).sort((a, b) => b[1] - a[1]).slice(0, n)
}

function pct(a, b) {
  return b ? ((a / b) * 100).toFixed(0) + '%' : '-'
}

const decisions = byKind.decision || 0
const results = byKind.result || 0
const avgTook = took.length ? (took.reduce((a, b) => a + b, 0) / took.length).toFixed(0) : '-'

console.log(`\n📂 ${dir}`)
console.log(`   文件 ${files.length} 个 · 行 ${rows.length}（坏行 ${bad}）· 丢弃 ${dropped}`)
console.log('\n== 行类型 ==')
for (const [k, v] of top(byKind)) console.log(`   ${k.padEnd(10)} ${String(v).padStart(6)}`)

console.log('\n== 目标分布（decision.goal） ==')
for (const [g, n] of top(goals)) {
  const a = okByGoal[g] || { ok: 0, fail: 0, arrived: 0, movedSum: 0, movedN: 0 }
  const total = a.ok + a.fail
  const movedAvg = a.movedN ? (a.movedSum / a.movedN).toFixed(1) : '-'
  console.log(`   ${g.padEnd(14)} ${String(n).padStart(5)}  执行成功 ${pct(a.ok, total)}  ` +
              `到达 ${pct(a.arrived, total)}  平均移动 ${movedAvg}  动作 ${actionByGoal[g] || '-'}`)
}

console.log('\n== 依据分布（basis：有多少决策不是纯规则） ==')
for (const [b, n] of top(basis)) console.log(`   ${b.padEnd(10)} ${String(n).padStart(6)}  ${pct(n, decisions)}`)

if (Object.keys(failReasons).length) {
  console.log('\n== 失败原因 Top ==')
  for (const [r, n] of top(failReasons)) console.log(`   ${String(n).padStart(5)}  ${r}`)
}

console.log('\n== 决策→结果耗时 ==')
console.log(`   result 行 ${results} · 平均 tookMs ${avgTook}`)
console.log('')
