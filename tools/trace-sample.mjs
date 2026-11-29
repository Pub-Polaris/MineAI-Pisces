#!/usr/bin/env node
/**
 * trace-sample —— 从语料里采样"MC-HLE 情境题"骨架（docs/EVAL.md）。
 *
 * 用法：
 *   node tools/trace-sample.mjs [--dir <trace目录>] [--n 8] [--out docs/eval/mc-hle-v0.jsonl]
 *
 * 做什么：
 *   · 读 episode（先跑 tools/trace-episodes.mjs，或本工具内部调用同逻辑）
 *   · 按"值得问"打分：失败片段 / 反射介入 / 夜间离家 / 低血 / 空腹 / 资源贫瘠
 *   · 为每个片段生成局面描述 + 三个问题 + trace 引用
 *   · expert_answer 留空（由人/我后续填，见 docs/EVAL.md 的盲评流程）
 *
 * 注意：这只是**题目骨架**，不是自动出的答案。专家答案必须是人的判断。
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
const n = Number(arg('n', 8)) || 8
const lastMin = Number(arg('last-min', 0)) || 0
const out = String(arg('out', path.join(ROOT, 'docs', 'eval', 'mc-hle-v0.jsonl')))

function listJsonl(d) {
  if (!fs.existsSync(d)) return []
  const res = []
  for (const f of fs.readdirSync(d)) {
    const full = path.join(d, f)
    if (fs.statSync(full).isDirectory()) res.push(...listJsonl(full))
    else if (f.endsWith('.jsonl')) res.push(full)
  }
  return res.sort()
}

const files = listJsonl(dir)
if (!files.length) {
  console.error(`❌ ${dir} 下没有 .jsonl`)
  process.exit(1)
}

const rows = []
for (const f of files) {
  for (const line of fs.readFileSync(f, 'utf8').split('\n')) {
    if (!line.trim()) continue
    try {
      rows.push(JSON.parse(line))
    } catch { /* skip */ }
  }
}
rows.sort((a, b) => (a.t || 0) - (b.t || 0))

// 只看最近 N 分钟（修复后的语料才有意义）
if (lastMin > 0) {
  const maxT = rows.length ? rows[rows.length - 1].t : 0
  const from = maxT - lastMin * 60_000
  for (let i = rows.length - 1; i >= 0; i--) {
    if ((rows[i].t || 0) < from) rows.splice(i, 1)
  }
}

const decisions = rows.filter((r) => r.k === 'decision')
const results = rows.filter((r) => r.k === 'result')
const events = rows.filter((r) => r.k === 'event')

/** 中文局面描述 */
function describe(dec) {
  const f = dec.feature || {}
  const parts = []
  parts.push(f.isNight ? '夜里' : '白天')
  if (f.inWater) parts.push('在水里')
  if (f.y < 40) parts.push('在地下很深')
  parts.push(`hp=${fmt(f.hp)}/20`)
  parts.push(`food=${fmt(f.food)}/20`)
  if ((f.hostileDist ?? 999) < 10) parts.push(`最近的怪 ${fmt(f.hostileDist)} 格`)
  else if ((f.hostileDist ?? 999) < 24) parts.push(`远处有怪（${fmt(f.hostileDist)} 格）`)
  else parts.push('附近没怪')
  const inv = []
  if (f.logs) inv.push(`原木 ×${f.logs}`)
  if (f.planks) inv.push(`木板 ×${f.planks}`)
  if (f.sticks) inv.push(`木棍 ×${f.sticks}`)
  if (f.cobble) inv.push(`圆石 ×${f.cobble}`)
  if (f.foodItems) inv.push(`食物 ×${f.foodItems}`)
  if (f.table) inv.push('工作台')
  if (f.furnace) inv.push('熔炉')
  if (f.woodenPickaxe) inv.push('木镐')
  if (f.pickaxe) inv.push('镐')
  parts.push(inv.length ? '背包：' + inv.join('、') : '背包空')
  if ((f.baseDist ?? 999) < 999) parts.push(`离家 ${fmt(f.baseDist)} 格`)
  return parts.join('，') + '。'
}

function fmt(v) {
  if (v === undefined || v === null) return '?'
  return Number.isInteger(v) ? String(v) : v.toFixed(1)
}

/** 给每个 decision 找到它之后的第一条 result（同一 goal 近似匹配） */
function resultAfter(idx, goal) {
  for (let i = idx + 1; i < Math.min(idx + 4, results.length); i++) {
    const r = results[i]
    if (!r || r.goal !== goal) continue
    return r
  }
  return null
}

const candidates = []
for (let i = 0; i < decisions.length; i++) {
  const dec = decisions[i]
  const f = dec.feature || {}
  const res = resultAfter(i, dec.goal)
  let score = 0
  const tags = []
  if (res && res.ok === false) { score += 3; tags.push('failure') }
  if (dec.reflex) { score += 3; tags.push('reflex:' + dec.reflex) }
  if (f.isNight && (f.baseDist ?? 0) > 16) { score += 2; tags.push('night_far') }
  if ((f.hp ?? 20) <= 8) { score += 2; tags.push('low_hp') }
  if ((f.food ?? 20) <= 10) { score += 2; tags.push('hungry') }
  if (!f.logs && !f.cobble && !f.foodItems) { score += 1; tags.push('empty_inv') }
  if (dec.basis === 'motive') { score += 1; tags.push('motive') }
  if (score > 0) candidates.push({ dec, res, score, tags, idx: i })
}

candidates.sort((a, b) => b.score - a.score || a.dec.t - b.dec.t)
// 去重：同一个 goal 最多取 2 题；与已选题时间上至少隔 40 秒（避免同一秒刷屏）
const picked = []
const perGoal = {}
const pickedTimes = []
const MIN_GAP_MS = 40_000
for (const c of candidates) {
  if (picked.length >= n) break
  const g = c.dec.goal
  perGoal[g] = perGoal[g] || 0
  if (perGoal[g] >= 2) continue
  if (pickedTimes.some((t) => Math.abs(t - c.dec.t) < MIN_GAP_MS)) continue
  perGoal[g]++
  pickedTimes.push(c.dec.t)
  picked.push(c)
}

fs.mkdirSync(path.dirname(out), { recursive: true })
const lines = picked.map((c, i) => {
  const dec = c.dec
  const item = {
    id: `mc-hle-${String(i + 1).padStart(4, '0')}`,
    situation: describe(dec),
    snapshot: {
      t: dec.t,
      tick: dec.tick,
      pos: dec.pos,
      feature: dec.feature,
      inventoryHint: '见 feature 的计数',
    },
    questions: [
      { q: 'next_action', ask: '下一秒做什么？' },
      { q: 'plan_5m', ask: '未来 5 分钟的计划？' },
      { q: 'why', ask: '为什么这么做（依据是哪类知识/记忆）？' },
    ],
    current_behavior: {
      goal: dec.goal,
      action: dec.action,
      basis: dec.basis,
      ref: dec.ref,
      reason: dec.reason,
      result: c.res ? { ok: c.res.ok, reason: c.res.reason, moved: c.res.moved, arrived: c.res.arrived } : null,
    },
    expert_answer: null,
    expert_status: 'draft-pending',
    tags: c.tags,
  }
  return JSON.stringify(item)
})

fs.writeFileSync(out, lines.join('\n') + '\n', 'utf8')

console.log(`\n📂 ${dir}`)
console.log(`   decision ${decisions.length} · event ${events.length} · 候选 ${candidates.length}`)
console.log(`   取样 ${picked.length} 题 → ${out}`)
for (const c of picked) {
  console.log(`   ${new Date(c.dec.t).toISOString().slice(11, 19)} [${c.score}] ${c.dec.goal.padEnd(12)} ` +
    `${c.dec.action} · ${c.tags.join('|')}`)
  console.log(`        ${describe(c.dec)}`)
}
console.log('')
