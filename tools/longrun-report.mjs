#!/usr/bin/env node
/**
 * longrun-report —— 把 trace-stats --json 的结果渲染成一份长跑审计 Markdown。
 *
 * 用法：
 *   node tools/longrun-report.mjs --json-file .data/longrun/audit-20261201-2310.json \
 *        [--out docs/DSH/长跑审计_261201.md] [--window-min 120] [--date 2026-12-01]
 *
 * 只做"机械段落"（数字/表格/失败原因），结论与"下一步"留空给人写；
 * 数据口径与 tools/trace-stats.mjs 一致，不重新统计。
 */
import fs from 'node:fs'
import path from 'node:path'

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const jsonFile = arg('json-file', null)
if (!jsonFile) {
  console.error('❌ 需要 --json-file <trace-stats --json 输出>')
  process.exit(2)
}
const windowMin = Number(arg('window-min', 120))
const date = String(arg('date', new Date().toISOString().slice(0, 10)))
const out = arg('out', null)

let d
try {
  d = JSON.parse(fs.readFileSync(String(jsonFile), 'utf8'))
} catch (e) {
  console.error(`❌ 读不了 ${jsonFile}：${e.message}`)
  process.exit(1)
}

const pct = (x) => (typeof x === 'number' ? `${(x * 100).toFixed(1)}%` : '-')
const n = (x) => (typeof x === 'number' ? String(x) : '-')
const lines = []
lines.push(`# 长跑审计（${date}，最近 ${windowMin} 分钟）`)
lines.push('')
lines.push(`> 数据：\`${d.dir || '?'}\` · 文件 ${n(d.files)} · 行 ${n(d.rows)}（坏行 ${n(d.badRows)}，丢弃 ${n(d.dropped)}）`)
lines.push('> 口径：\`tools/trace-stats.mjs --json\`；本文件由 \`tools/longrun-report.mjs\` 生成机械段落，结论/下一步人工补。')
lines.push('')
lines.push('## 1. 行类型')
lines.push('')
lines.push('| 类型 | 数量 |')
lines.push('| --- | --- |')
for (const [k, v] of Object.entries(d.kinds || {})) lines.push(`| ${k} | ${v} |`)
lines.push('')
lines.push('## 2. 目标分布')
lines.push('')
lines.push('| 目标 | 决策 | 成功 | 失败 | 到达 | 平均移动 | 动作 | 主要失败原因 |')
lines.push('| --- | --- | --- | --- | --- | --- | --- | --- |')
const goals = Object.entries(d.goals || {}).sort((a, b) => b[1].decisions - a[1].decisions)
for (const [g, s] of goals) {
  const tf = (s.topFailures || []).map(([r, c]) => `${r}×${c}`).join('，') || '-'
  lines.push(`| ${g} | ${s.decisions} | ${s.ok} | ${s.fail} | ${s.arrived} | ${s.movedAvg ?? '-'} | ${s.action || '-'} | ${tf} |`)
}
lines.push('')
lines.push('## 3. 失败原因 Top')
lines.push('')
const fr = d.failReasons || []
if (!fr.length) lines.push('（无）')
else {
  lines.push('| 原因 | 次数 |')
  lines.push('| --- | --- |')
  for (const [r, c] of fr.slice(0, 15)) lines.push(`| ${r} | ${c} |`)
}
lines.push('')
lines.push('## 4. 质量指标')
lines.push('')
const a = d.attack || {}
lines.push(`- 攻击：${n(a.attacks)} 次，成功 ${n(a.ok)}（${a.attacks ? ((a.ok / a.attacks) * 100).toFixed(0) : '-'}%），无伤 ${n(a.noEffect)}，无视线 ${n(a.noLos)}，失败 ${n(a.failed)}`)
const st = d.stuck || {}
const goalStuck = Object.entries(st.byGoal || {}).sort((x, y) => y[1] - x[1]).slice(0, 5)
  .map(([g, c]) => `${g}×${c}`).join('，') || '-'
lines.push(`- 卡死：no-path ${n(st.total)}，最长连续 ${n(st.maxStreak)}（${st.worstGoal || '-'}），分布 ${goalStuck}`)
const dn = d.dayNight || {}
for (const k of ['day', 'night']) {
  const v = dn[k] || {}
  const rate = v.results ? ((v.fail / v.results) * 100).toFixed(0) + '%' : '-'
  lines.push(`- ${k === 'day' ? '白天' : '夜里'}：决策 ${n(v.decisions)} · 结果 ${n(v.results)} · 失败率 ${rate}`)
}
const au = d.autonomy || {}
lines.push(`- 死亡/重生：${n(d.deaths)} 次${typeof d.deathRatePerHour === 'number' ? '（' + d.deathRatePerHour + ' 次/小时）' : ''}`)
if (d.deathCauses && Object.keys(d.deathCauses).length) {
  const causes = Object.entries(d.deathCauses)
    .sort((a, b) => b[1] - a[1])
    .map(([k, v]) => `${k}×${v}`)
    .join(' / ')
  lines.push(`- 死亡原因：${causes}`)
}
lines.push(`- 自主决策：${au.aloneRate ?? '-'}%（玩家在场 ${pct((au.near || 0) / Math.max(1, au.total || 1))}，未知 ${n(au.unknown)}）`)
lines.push('')
lines.push('## 5. 结论（人工补）')
lines.push('')
lines.push('- ✅ 存活/卡死：')
lines.push('- ⚠ 主要问题：')
lines.push('- 证据（日志/位置/时间）：')
lines.push('')
lines.push('## 6. 下一步（人工补）')
lines.push('')
lines.push('1. ')
lines.push('2. ')

const md = lines.join('\n') + '\n'
if (out) {
  fs.mkdirSync(path.dirname(path.resolve(String(out))), { recursive: true })
  fs.writeFileSync(String(out), md, 'utf8')
  console.log(`✅ 审计报告已写 ${out}（${goals.length} 个目标）`)
} else {
  process.stdout.write(md)
}
