/**
 * 跨身体决策核的 parity 测试（M6.4a）
 *
 * 用 MCS trace 里的 decision 样本（feature + scores）验证：
 *   JS utilities(feature) 与 Java 记录的 scores 只差一个日程倍率（1 / 1.25 / 0.5）。
 * 这能证明公式逐项对齐，而不依赖把 Java 脑跑起来。
 */
import fs from 'node:fs'
import assert from 'node:assert'
import { featureFromMap } from '../brain/feature.mjs'
import { GOALS, utilities } from '../brain/goals.mjs'

const file = new URL('./fixtures/parity-decisions.jsonl', import.meta.url)
const rows = fs.readFileSync(file, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l))
const MULTIPLIERS = [1, 1.25, 0.5]
let checks = 0
let valid = 0
let chosenSame = 0
const bad = []

for (const row of rows) {
  const f = featureFromMap(row.feature)
  const js = utilities(f)
  for (const g of GOALS) {
    const j = js[g]
    const s = row.scores?.[g]
    if (typeof s !== 'number' || !(j > 1e-9)) continue
    checks++
    const ratio = s / j
    if (MULTIPLIERS.some((m) => Math.abs(ratio - m) <= 0.03)) valid++
    else if (bad.length < 6) bad.push({ goal: g, java: s, js: j, ratio })
  }
  // 无日程倍率的近似选择（仅报告，不作硬门禁；Java 决策带日程/滞后）
  const best = GOALS.slice().sort((a, b) => js[b] - js[a])[0]
  if (best === row.goal) chosenSame++
}

const rate = checks ? valid / checks : 0
console.log(`parity: rows=${rows.length} checks=${checks} valid=${valid} rate=${(rate * 100).toFixed(1)}% chosenSame=${chosenSame}`)
if (bad.length) console.log('mismatch samples:', JSON.stringify(bad, null, 2))
assert.ok(checks >= 100, 'parity fixture 太小')
assert.ok(rate >= 0.9, `parity 公式一致率不足 90%：${(rate * 100).toFixed(1)}%`)
console.log('parity.test: PASS')
