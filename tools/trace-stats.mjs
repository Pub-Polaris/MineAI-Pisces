#!/usr/bin/env node
/**
 * trace-stats —— 读策略语料（docs/TRACE.md），出统计。
 *
 * 用法：
 *   node tools/trace-stats.mjs [--dir <目录>] [--limit N] [--last-min N] [--json]
 *
 * 只读文件，不写。没数据直接退出码 1（不假装成功）。
 *
 * 输出解决的问题：
 *   · 她这半天在干什么（goal 分布）
 *   · 哪些动作老失败（失败原因 Top；每个目标 Top3）
 *   · 攻击质量（空挥/没视线/打了不掉血）
 *   · 卡死（连续 no-path 最长 streak）
 *   · 白天/夜里行为差异
 *   · 有多少决策真的用了知识/动机（basis 分布）
 *   · 决策到结果要多久
 *
 * --json 输出结构化结果，给 trace-dataset / CI 用。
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
const asJson = process.argv.includes('--json')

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

if (lastMin > 0 && rows.length) {
  const maxT = rows[rows.length - 1].t || 0
  const from = maxT - lastMin * 60_000
  for (let i = rows.length - 1; i >= 0; i--) if ((rows[i].t || 0) < from) rows.splice(i, 1)
}

function r4(x) { return typeof x === 'number' ? Math.round(x * 100) / 100 : null }
const byKind = {}
let respawns = 0
const deathCauses = {}
const goals = {}
const basis = {}
const okByGoal = {}
const failByGoal = {}
const actionByGoal = {}
const failReasons = {}
const attack = { attacks: 0, ok: 0, fail: 0, noEffect: 0, noLos: 0, failed: 0 }
const stuck = { total: 0, maxStreak: 0, worstGoal: null, byGoal: {} }
const dayNight = {
  day: { decisions: 0, results: 0, fail: 0 },
  night: { decisions: 0, results: 0, fail: 0 },
}
const autonomy = { total: 0, near: 0, alone: 0, unknown: 0 }
let took = 0
let tookN = 0
let dropped = 0

let lastDecision = null
let streak = 0
let streakGoal = null

for (const r of rows) {
  byKind[r.k] = (byKind[r.k] || 0) + 1
  if (r.k === 'decision') {
    lastDecision = r
    goals[r.goal] = (goals[r.goal] || 0) + 1
    basis[r.basis || 'unknown'] = (basis[r.basis || 'unknown'] || 0) + 1
    if (r.action) actionByGoal[r.goal] = r.action
    const night = r.feature && r.feature.isNight === true
    dayNight[night ? 'night' : 'day'].decisions++
    // 自主决策占比（M2 指标）：玩家 16 格内算"玩家在场"，否则算自主
    autonomy.total++
    const pd = r.feature && typeof r.feature.playerDist === 'number' ? r.feature.playerDist : null
    if (pd === null) autonomy.unknown++
    else if (pd < 16) autonomy.near++
    else autonomy.alone++
  } else if (r.k === 'result') {
    const g = r.goal || (lastDecision && lastDecision.goal) || 'unknown'
    okByGoal[g] = okByGoal[g] || { ok: 0, fail: 0, arrived: 0, movedSum: 0, movedN: 0 }
    if (r.ok) okByGoal[g].ok++
    else {
      okByGoal[g].fail++
      const reason = r.reason || 'unknown'
      failReasons[reason] = (failReasons[reason] || 0) + 1
      failByGoal[g] = failByGoal[g] || {}
      failByGoal[g][reason] = (failByGoal[g][reason] || 0) + 1
    }
    if (r.arrived === true) okByGoal[g].arrived++
    if (typeof r.moved === 'number') {
      okByGoal[g].movedSum += r.moved
      okByGoal[g].movedN++
    }
    if (typeof r.tookMs === 'number') {
      took += r.tookMs
      tookN++
    }
    const night = lastDecision && lastDecision.feature && lastDecision.feature.isNight === true
    dayNight[night ? 'night' : 'day'].results++
    if (!r.ok) dayNight[night ? 'night' : 'day'].fail++

    // 攻击质量：ATTACK/SURVIVE/HUNT 的失败原因
    if (r.action === 'ATTACK' || g === 'survive' || g === 'attack') {
      attack.attacks++
      if (r.ok) attack.ok++
      else {
        attack.fail++
        if (r.reason === 'attack-no-effect') attack.noEffect++
        else if (r.reason === 'no-los') attack.noLos++
        else if (r.reason === 'attack-failed') attack.failed++
      }
    }

    // 卡死：连续 no-path
    if (r.reason === 'no-path') {
      stuck.total++
      stuck.byGoal[g] = (stuck.byGoal[g] || 0) + 1
      if (streakGoal === g) streak++
      else {
        streakGoal = g
        streak = 1
      }
      if (streak > stuck.maxStreak) {
        stuck.maxStreak = streak
        stuck.worstGoal = g
      }
    } else {
      streak = 0
      streakGoal = null
    }
  } else if (r.k === 'event' && r.type === 'respawn') {
    respawns++
    const cause = (r.data && r.data.cause) || r.cause || "unknown"
    deathCauses[cause] = (deathCauses[cause] || 0) + 1
  } else if (r.k === 'beat' && typeof r.dropped === 'number') {
    dropped = Math.max(dropped, r.dropped)
  }
}

function top(obj, n = limit) {
  return Object.entries(obj || {}).sort((a, b) => b[1] - a[1]).slice(0, n)
}
function pct(a, b) {
  return b ? ((a / b) * 100).toFixed(0) + '%' : '-'
}

const decisions = byKind.decision || 0
const results = byKind.result || 0
const avgTook = tookN ? Math.round(took / tookN) : 0

const data = {
  dir,
  files: files.length,
  rows: rows.length,
  badRows: bad,
  dropped,
  kinds: byKind,
  deaths: respawns,
  deathRatePerHour: lastMin > 0 ? r4(respawns * 60 / lastMin) : null,
  deathCauses,
  decisions,
  results,
  avgTookMs: avgTook,
  goals: Object.fromEntries(Object.entries(goals).map(([g, n]) => [g, {
    decisions: n,
    ok: (okByGoal[g] || {}).ok || 0,
    fail: (okByGoal[g] || {}).fail || 0,
    arrived: (okByGoal[g] || {}).arrived || 0,
    movedAvg: (okByGoal[g] || {}).movedN
      ? +((okByGoal[g].movedSum / okByGoal[g].movedN).toFixed(1)) : null,
    action: actionByGoal[g] || null,
    topFailures: top(failByGoal[g] || {}, 3),
  }])),
  basis,
  failReasons: top(failReasons, 30),
  attack,
  stuck,
  dayNight,
  autonomy: { ...autonomy, aloneRate: autonomy.total
    ? +((autonomy.alone / autonomy.total) * 100).toFixed(1) : null },
}

if (asJson) {
  console.log(JSON.stringify(data, null, 2))
  process.exit(0)
}

console.log(`\n📂 ${dir}`)
console.log(`   文件 ${files.length} 个 · 行 ${rows.length}（坏行 ${bad}）· 丢弃 ${dropped}`)
console.log('\n== 行类型 ==')
for (const [k, v] of top(byKind)) console.log(`   ${k.padEnd(10)} ${String(v).padStart(6)}`)
if (respawns > 0) {
  const rate = lastMin > 0 ? `（${(respawns * 60 / lastMin).toFixed(1)} 次/小时）` : ''
  console.log(`   死亡/重生 ${respawns} 次${rate}`)
}

console.log('\n== 目标分布（decision.goal） ==')
for (const [g, n] of top(goals)) {
  const a = okByGoal[g] || { ok: 0, fail: 0, arrived: 0, movedSum: 0, movedN: 0 }
  const total = a.ok + a.fail
  const movedAvg = a.movedN ? (a.movedSum / a.movedN).toFixed(1) : '-'
  console.log(`   ${g.padEnd(14)} ${String(n).padStart(5)}  执行成功 ${pct(a.ok, total)}  ` +
              `到达 ${pct(a.arrived, total)}  平均移动 ${movedAvg}  动作 ${actionByGoal[g] || '-'}`)
  for (const [reason, c] of top(failByGoal[g] || {}, 3)) {
    console.log(`        └ ${reason} ×${c}`)
  }
}

console.log('\n== 依据分布（basis：有多少决策不是纯规则） ==')
for (const [b, n] of top(basis)) console.log(`   ${b.padEnd(10)} ${String(n).padStart(6)}  ${pct(n, decisions)}`)

if (attack.attacks) {
  console.log('\n== 攻击质量 ==')
  console.log(`   攻击结果 ${attack.attacks} · 成功 ${pct(attack.ok, attack.attacks)}` +
              ` · 打了不掉血 ${attack.noEffect} · 没视线 ${attack.noLos} · 攻击失败 ${attack.failed}`)
}

console.log('\n== 卡死 ==')
console.log(`   no-path ${stuck.total} · 最长连续 ${stuck.maxStreak}` +
            (stuck.worstGoal ? `（${stuck.worstGoal}）` : ''))
for (const [g, n] of top(stuck.byGoal, 5)) console.log(`   ${String(n).padStart(5)}  ${g}`)

console.log('\n== 自主决策（M2 指标：玩家 16 格内=在场） ==')
console.log('   自主 ' + pct(autonomy.alone, autonomy.total)
    + ' · 玩家在场 ' + pct(autonomy.near, autonomy.total)
    + ' · 未知 ' + pct(autonomy.unknown, autonomy.total))
console.log('\n== 白天 / 夜里 ==')
for (const phase of ['day', 'night']) {
  const d = dayNight[phase]
  console.log(`   ${phase.padEnd(5)} 决策 ${String(d.decisions).padStart(6)}` +
              ` 结果 ${String(d.results).padStart(6)} 失败率 ${pct(d.fail, d.results)}`)
}

if (Object.keys(failReasons).length) {
  console.log('\n== 失败原因 Top ==')
  for (const [r, n] of top(failReasons)) console.log(`   ${String(n).padStart(5)}  ${r}`)
}

console.log('\n== 决策→结果耗时 ==')
console.log(`   result 行 ${results} · 平均 tookMs ${avgTook}`)
console.log('')
