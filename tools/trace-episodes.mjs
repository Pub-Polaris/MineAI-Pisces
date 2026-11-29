#!/usr/bin/env node
/**
 * trace-episodes —— 把策略语料切成 episode（docs/TRACE.md §5）。
 *
 * 用法：
 *   node tools/trace-episodes.mjs [--dir <trace目录>] [--out <文件>] [--min-decisions N]
 *
 * 切分边界（满足任一）：
 *   · 主目标变化（decision.goal 变了）
 *   · 关键事件：death / respawn / pickup / craft / obsession_done
 *   · 决策间隔 > 10 秒（空闲/断档）
 *
 * 输出每个 episode：
 *   { id, start, end, goal, decisions, actions:[{goal,action,ok,reason,moved,arrived}],
 *     situation（首个 decision 的 feature 摘要）, outcome（首末特征差）, tags }
 *
 * 这是"编织长决策串"的素材库：以后 L2 检索相似情境下的成功序列。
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
const out = String(arg('out', path.join(dir, '..', 'episodes.json')))
const minDecisions = Number(arg('min-decisions', 2)) || 2
const GAP_MS = 10_000
const BOUNDARY_EVENTS = new Set(['death', 'respawn', 'pickup', 'craft', 'obsession_done'])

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
  console.error(`❌ ${dir} 下没有 .jsonl（先开 debug.trace 跑一会儿）`)
  process.exit(1)
}

/** 读所有行，按 t 排序（多分片时保证时序） */
const rows = []
for (const f of files) {
  const text = fs.readFileSync(f, 'utf8')
  for (const line of text.split('\n')) {
    if (!line.trim()) continue
    try {
      rows.push(JSON.parse(line))
    } catch {
      /* 坏行跳过 */
    }
  }
}
rows.sort((a, b) => (a.t || 0) - (b.t || 0))

const FEATURE_KEYS = ['hp', 'food', 'isNight', 'hostileDist', 'logs', 'cobble', 'table',
  'furnace', 'pickaxe', 'woodenPickaxe', 'planks', 'sticks', 'foodItems', 'coal', 'charcoal']

function situationOf(dec) {
  const f = dec.feature || {}
  const s = {}
  for (const k of FEATURE_KEYS) if (f[k] !== undefined) s[k] = f[k]
  if (dec.pos) s.pos = dec.pos
  return s
}

function outcomeOf(firstFeature, lastFeature) {
  if (!firstFeature || !lastFeature) return {}
  const d = {}
  for (const k of ['logs', 'cobble', 'planks', 'sticks', 'foodItems', 'table', 'furnace',
    'woodenPickaxe', 'coal', 'charcoal']) {
    const a = firstFeature[k] || 0
    const b = lastFeature[k] || 0
    if (b !== a) d[k] = b - a
  }
  const hp = (lastFeature.hp || 0) - (firstFeature.hp || 0)
  if (hp !== 0) d.hp = Math.round(hp * 10) / 10
  return d
}

/** 一个 episode 的累加器 */
function newEp(isFirst, dec) {
  return {
    start: dec.t,
    end: dec.t,
    goal: dec.goal,
    decisions: 0,
    actions: [],
    situation: situationOf(dec),
    firstFeature: dec.feature,
    lastFeature: dec.feature,
    tags: new Set(isFirst ? ['start'] : []),
  }
}

const episodes = []
let cur = null
let lastDecisionAt = 0

for (const r of rows) {
  if (r.k === 'decision') {
    const boundary = cur == null
      || r.goal !== cur.goal
      || r.t - lastDecisionAt > GAP_MS
    if (boundary && cur != null) {
      episodes.push(finalize(cur))
    }
    if (boundary) cur = newEp(episodes.length === 0, r)
    cur.decisions++
    cur.end = r.t
    cur.lastFeature = r.feature
    if (r.reflex) cur.tags.add('reflex')
    lastDecisionAt = r.t
  } else if (r.k === 'result') {
    if (cur == null) continue
    cur.actions.push({
      goal: r.goal,
      action: r.action,
      ok: r.ok === true,
      reason: r.reason || null,
      moved: typeof r.moved === 'number' ? r.moved : null,
      arrived: r.arrived === true,
    })
    if (r.ok === false) cur.tags.add('failure')
    if (r.arrived === true) cur.tags.add('arrived')
  } else if (r.k === 'event') {
    if (BOUNDARY_EVENTS.has(r.type) && cur != null) {
      cur.tags.add('event:' + r.type)
      episodes.push(finalize(cur))
      cur = null
    }
  }
}
if (cur != null) episodes.push(finalize(cur))

function finalize(ep) {
  const okCount = ep.actions.filter((a) => a.ok).length
  const arrivedCount = ep.actions.filter((a) => a.arrived).length
  const movedSum = ep.actions.reduce((s, a) => s + (a.moved || 0), 0)
  return {
    id: `ep-${ep.start}`,
    start: ep.start,
    end: ep.end,
    durationMs: ep.end - ep.start,
    goal: ep.goal,
    decisions: ep.decisions,
    actions: ep.actions,
    okRate: ep.actions.length ? Math.round((okCount / ep.actions.length) * 100) / 100 : null,
    arrivedRate: ep.actions.length ? Math.round((arrivedCount / ep.actions.length) * 100) / 100 : null,
    moved: Math.round(movedSum * 10) / 10,
    situation: ep.situation,
    outcome: outcomeOf(ep.firstFeature, ep.lastFeature),
    tags: [...ep.tags],
  }
}

const kept = episodes.filter((e) => e.decisions >= minDecisions)
fs.mkdirSync(path.dirname(out), { recursive: true })
fs.writeFileSync(out, JSON.stringify({ v: 1, dir, episodes: kept }, null, 1), 'utf8')

const goals = {}
for (const e of kept) goals[e.goal] = (goals[e.goal] || 0) + 1
const top = Object.entries(goals).sort((a, b) => b[1] - a[1]).slice(0, 8)
const avgDec = kept.length ? (kept.reduce((s, e) => s + e.decisions, 0) / kept.length).toFixed(1) : '-'

console.log(`\n📂 ${dir}`)
console.log(`   行 ${rows.length} · episode ${episodes.length}（保留 ≥${minDecisions} 决策：${kept.length}）`)
console.log(`   平均每段决策 ${avgDec} · 输出 ${out}`)
console.log('\n== 目标分布 ==')
for (const [g, n] of top) console.log(`   ${g.padEnd(14)} ${String(n).padStart(4)}`)

const interesting = kept
  .filter((e) => e.actions.some((a) => !a.ok) || e.tags.some((t) => t.startsWith('event:')))
  .slice(-5)
if (interesting.length) {
  console.log('\n== 最近的可复盘片段 ==')
  for (const e of interesting) {
    const why = e.actions.filter((a) => !a.ok).map((a) => a.reason).filter(Boolean)
    console.log(`   ${new Date(e.start).toISOString().slice(11, 19)} ${e.goal.padEnd(12)} ` +
      `决策 ${String(e.decisions).padStart(2)} 失败 ${why.slice(0, 2).join(',') || '-'} ` +
      `tags=${e.tags.join('|')}`)
  }
}
console.log('')
