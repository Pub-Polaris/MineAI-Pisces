#!/usr/bin/env node
// test-audit-diff.mjs —— audit-diff 的 fixture 自测
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'audit-diff-'))
const A = {
  rows: 100, kinds: { decision: 60, result: 50 },
  stuck: { total: 10 }, deaths: 20, deathRatePerHour: 10,
  goals: { shelter: { fail: 30 }, survive: { fail: 20 }, idle: { fail: 5 } },
  basis: { rule: 90, policy: 10 }, autonomy: { aloneRate: 100 },
}
const B = {
  rows: 120, kinds: { decision: 70, result: 60 },
  stuck: { total: 4 }, deaths: 2, deathRatePerHour: 1,
  goals: { shelter: { fail: 8 }, survive: { fail: 5 }, idle: { fail: 1 } },
  basis: { rule: 95, policy: 5 }, autonomy: { aloneRate: 100 },
}
const a = path.join(tmp, 'a.json')
const b = path.join(tmp, 'b.json')
fs.writeFileSync(a, JSON.stringify(A), 'utf8')
fs.writeFileSync(b, JSON.stringify(B), 'utf8')

const script = path.join(import.meta.dirname, 'audit-diff.mjs')
let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) pass++
  else { fail++; console.log(`  FAIL ${name} ${detail}`) }
}

const r = spawnSync(process.execPath, [script, '--before', a, '--after', b], { encoding: 'utf8' })
t('exit=0', r.status === 0, r.stderr)
t('含表头', r.stdout.includes('| 指标 | before | after | delta |'))
t('死亡行 20 -> 2', r.stdout.includes('| 死亡/重生 | 20 | 2 | -18 |'))
t('no-path 行 10 -> 4', r.stdout.includes('| no-path | 10 | 4 | -6 |'))
t('policy 占比 10% -> 5%', r.stdout.includes('| policy 占比 | 10.0% | 5.0% | -5.0pp |'))

const j = spawnSync(process.execPath, [script, '--before', a, '--after', b, '--json'], { encoding: 'utf8' })
let data = null
try { data = JSON.parse(j.stdout) } catch {}
t('JSON 合法', data !== null, j.stdout.slice(0, 120))
t('JSON 含 delta', data && data.rows.find((x) => x.name === '死亡/重生').delta === -18)

const miss = spawnSync(process.execPath, [script, '--before', a], { encoding: 'utf8' })
t('缺 --after exit=2', miss.status === 2, String(miss.status))
const bad = spawnSync(process.execPath, [script, '--before', a, '--after', path.join(tmp, 'nope.json')], { encoding: 'utf8' })
t('文件不存在 exit=1', bad.status === 1, String(bad.status))

fs.rmSync(tmp, { recursive: true, force: true })
console.log(`\n  audit-diff: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
