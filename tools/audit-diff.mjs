#!/usr/bin/env node
/**
 * audit-diff —— 对比两份 trace-stats --json（长跑审计前后窗口）。
 *
 * 用法：
 *   node tools/audit-diff.mjs --before .data/longrun/audit-A.json --after .data/longrun/audit-B.json [--json]
 *
 * 输出人类可读对照表：行/决策/结果/no-path/死亡与死亡每小时/目标成功率/策略接管占比/自主率。
 */
import fs from 'node:fs'

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const before = arg('before', null)
const after = arg('after', null)
if (!before || !after) {
  console.error('❌ 需要 --before <json> 和 --after <json>')
  process.exit(2)
}

function load(file) {
  try {
    return JSON.parse(fs.readFileSync(String(file), 'utf8'))
  } catch (e) {
    console.error(`❌ 读不了 ${file}：${e.message}`)
    process.exit(1)
  }
}

const A = load(before)
const B = load(after)

const num = (x) => (typeof x === 'number' ? x : 0)
const pct = (x) => (typeof x === 'number' ? `${(x * 100).toFixed(1)}%` : '-')

function goalStat(d, goal, key) {
  const g = (d.goals || {})[goal]
  return g ? num(g[key]) : 0
}

function policyShare(d) {
  const b = d.basis || {}
  const total = Object.values(b).reduce((a, x) => a + x, 0) || 1
  return num(b.policy) / total
}

const rows = [
  ['行数', num(A.rows), num(B.rows)],
  ['决策', num((A.kinds || {}).decision), num((B.kinds || {}).decision)],
  ['结果', num((A.kinds || {}).result), num((B.kinds || {}).result)],
  ['no-path', num((A.stuck || {}).total), num((B.stuck || {}).total)],
  ['死亡/重生', num(A.deaths), num(B.deaths)],
  ['死亡/小时', typeof A.deathRatePerHour === 'number' ? A.deathRatePerHour : null,
    typeof B.deathRatePerHour === 'number' ? B.deathRatePerHour : null],
  ['shelter 失败', goalStat(A, 'shelter', 'fail'), goalStat(B, 'shelter', 'fail')],
  ['survive 失败', goalStat(A, 'survive', 'fail'), goalStat(B, 'survive', 'fail')],
  ['idle 失败', goalStat(A, 'idle', 'fail'), goalStat(B, 'idle', 'fail')],
  ['policy 占比', policyShare(A), policyShare(B)],
  ['自主率', num((A.autonomy || {}).aloneRate), num((B.autonomy || {}).aloneRate)],
]

const data = {
  before: String(before), after: String(after),
  rows: rows.map(([name, a, b]) => ({
    name,
    before: a,
    after: b,
    delta: typeof a === 'number' && typeof b === 'number' ? b - a : null,
  })),
}

if (process.argv.includes('--json')) {
  console.log(JSON.stringify(data, null, 2))
  process.exit(0)
}

const fmt = (x, isPct) => {
  if (x === null || x === undefined) return '-'
  if (isPct) return pct(x)
  return String(Math.round(x * 100) / 100)
}
console.log(`📂 before ${before}`)
console.log(`📂 after  ${after}\n`)
console.log('| 指标 | before | after | delta |')
console.log('| --- | --- | --- | --- |')
for (const r of data.rows) {
  const isPct = r.name === 'policy 占比' || r.name === '自主率'
  const f = (x) => {
    if (isPct) return fmt(x, true)
    if (typeof x === 'number') return String(Math.round(x * 100) / 100)
    return '-'
  }
  const d = typeof r.delta === 'number'
    ? (isPct ? `${(r.delta * 100).toFixed(1)}pp` : (r.delta >= 0 ? '+' : '') + (Math.round(r.delta * 100) / 100))
    : '-'
  console.log(`| ${r.name} | ${f(r.before)} | ${f(r.after)} | ${d} |`)
}
