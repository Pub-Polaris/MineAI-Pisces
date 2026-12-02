/**
 * behavior-bench.mjs — M5'：客观行为记分卡（替代真人盲评）。
 *
 * 用户 2026-12-02 的口径：MC 玩家行为太多样，人类盲评噪声大；用**世界真相**的可复现指标：
 *   - 死亡/小时（越低越好）
 *   - 卡死（no-path）/小时
 *   - 攻击成功率
 *   - 决策成功率 / idle 占比
 *   - 目标多样性
 *
 * 用法：
 *   node tools/behavior-bench.mjs --dir P:\MCS\dshmc\trace\world --last-min 120
 *   node tools/behavior-bench.mjs --json-file .data/longrun/audit-xxx.json --json
 *
 * 退出码：0 全部达标；1 有未达标项（可用于每轮门禁）。
 */
import fs from 'node:fs'
import { spawnSync } from 'node:child_process'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')

function arg(name, fallback = null) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}
const asJson = process.argv.includes('--json')
const jsonFile = arg('json-file', null)
const dir = String(arg('dir', 'P:\\MCS\\dshmc\\trace\\world'))
const lastMin = Number(arg('last-min', 120))

function load() {
  if (jsonFile) return JSON.parse(fs.readFileSync(jsonFile, 'utf8'))
  const r = spawnSync(process.execPath, [path.join(HERE, 'trace-stats.mjs'),
    '--dir', dir, '--last-min', String(lastMin), '--json'], { encoding: 'utf8', cwd: ROOT })
  if (r.status !== 0) throw new Error((r.stderr || r.stdout || 'trace-stats 失败').trim())
  return JSON.parse(r.stdout)
}

function scorecard(s) {
  const hours = 1 // trace-stats 的 windows 未回传；按窗口内 deathRatePerHour 用
  const deathRate = Number(s.deathRatePerHour ?? 0)
  const noPath = Number(s.stuck?.total ?? 0)
  const attacks = Number(s.attack?.attacks ?? 0)
  const attackOk = Number(s.attack?.ok ?? 0)
  const attackRate = attacks ? attackOk / attacks : null
  const goals = s.goals || {}
  let decisions = 0
  for (const g of Object.values(goals)) decisions += Number(g.decisions ?? 0)
  const idle = Number(goals.idle?.decisions ?? 0)
  const idleRate = decisions ? idle / decisions : null
  const results = Number(s.results ?? 0)
  const failTotal = (s.failReasons || []).reduce((a, x) => a + Number(x[1] || 0), 0)
  const decisionRate = results ? Math.max(0, (results - failTotal) / results) : null
  const diversity = Object.keys(goals).length
  const metrics = [
    { key: 'deathsPerHour', label: '死亡/小时', value: deathRate, threshold: 1, pass: deathRate <= 1, critical: true, unit: 'rate' },
    { key: 'noPathCount', label: 'no-path 次数', value: noPath, threshold: 10, pass: noPath <= 10, critical: true, unit: 'count' },
    { key: 'attackRate', label: '攻击成功率', value: attackRate, threshold: 0.8, pass: attackRate == null ? true : attackRate >= 0.8, critical: true, unit: 'pct' },
    { key: 'decisionRate', label: '动作结果成功率', value: decisionRate, threshold: 0.7, pass: decisionRate == null ? true : decisionRate >= 0.7, critical: false, unit: 'pct' },
    { key: 'idleRate', label: 'idle 占比', value: idleRate, threshold: 0.5, pass: idleRate == null ? true : idleRate <= 0.5, critical: false, unit: 'pct' },
  ]
  return {
    window: { dir, lastMin },
    totals: { decisions, goals: diversity, attacks, attacksOk: attackOk },
    metrics,
    pass: metrics.filter((m) => m.critical).every((m) => m.pass),
    warnings: metrics.filter((m) => !m.critical && !m.pass).map((m) => m.key),
  }
}

const result = scorecard(load())
if (asJson) {
  console.log(JSON.stringify(result, null, 2))
} else {
  console.log(`📊 行为记分卡（${result.window.lastMin} 分钟窗口）`)
  for (const m of result.metrics) {
    const v = m.value == null ? '-' : m.unit === 'pct' ? (m.value * 100).toFixed(1) + '%' : m.unit === 'count' ? String(m.value) : m.value.toFixed(2)
    console.log(`  ${m.pass ? '✅' : (m.critical ? '❌' : '⚠️ ')} ${m.label}: ${v}（阈值 ${m.threshold}）`)
  }
  console.log(`  决策 ${result.totals.decisions} · 目标种类 ${result.totals.goals} · 攻击 ${result.totals.attacks}`)
  console.log(result.pass ? '\n✅ 关键指标达标' : '\n❌ 有关键指标未达标')
}
process.exit(result.pass ? 0 : 1)
