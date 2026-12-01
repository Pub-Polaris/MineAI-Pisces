#!/usr/bin/env node
// test-longrun-report.mjs —— longrun-report 的 fixture 自测（临时目录）
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'longrun-report-'))
const fixture = {
  dir: 'P:\\MCS\\dshmc\\trace\\world', files: 2, rows: 100, badRows: 0, dropped: 0,
  kinds: { decision: 60, result: 55, event: 3, beat: 2 },
  goals: {
    idle: { decisions: 40, ok: 36, fail: 4, arrived: 0, movedAvg: 0.5, action: 'WANDER',
      topFailures: [['no-path', 4]] },
    mine_iron: { decisions: 12, ok: 10, fail: 2, arrived: 2, movedAvg: 3.1, action: 'MINE',
      topFailures: [['no-pickaxe', 2]] },
  },
  failReasons: [['no-path', 4], ['no-pickaxe', 2]],
  attack: { attacks: 10, ok: 9, fail: 1, noEffect: 0, noLos: 1, failed: 0 },
  stuck: { total: 4, maxStreak: 2, worstGoal: 'idle', byGoal: { idle: 4 } },
  dayNight: { day: { decisions: 30, results: 28, fail: 1 }, night: { decisions: 30, results: 27, fail: 3 } },
  autonomy: { total: 60, near: 0, alone: 60, unknown: 0, aloneRate: 100 },
  deaths: 12, deathRatePerHour: 6,
}
const jf = path.join(tmp, 'audit.json')
fs.writeFileSync(jf, JSON.stringify(fixture), 'utf8')

const script = path.join(import.meta.dirname, 'longrun-report.mjs')
let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) pass++
  else { fail++; console.log(`  FAIL ${name} ${detail}`) }
}

const r = spawnSync(process.execPath, [script, '--json-file', jf, '--window-min', '120',
  '--date', '2026-12-01', '--out', path.join(tmp, 'report.md')], { encoding: 'utf8' })
t('exit=0', r.status === 0, r.stderr)
const md = fs.existsSync(path.join(tmp, 'report.md'))
  ? fs.readFileSync(path.join(tmp, 'report.md'), 'utf8') : ''
t('含标题/窗口', md.includes('长跑审计（2026-12-01，最近 120 分钟）'))
t('含目标表格', md.includes('mine_iron') && md.includes('no-pickaxe×2'))
t('含死亡数', md.includes('死亡/重生：12 次'))
t('含攻击质量', md.includes('攻击：10 次，成功 9（90%）'))
t('含卡死', md.includes('最长连续 2（idle）'))
t('含昼夜失败率', md.includes('夜里') && md.includes('失败率 11%'))
t('含自主决策 100%', md.includes('自主决策：100%'))
t('含人工补写占位', md.includes('## 5. 结论（人工补）') && md.includes('## 6. 下一步（人工补）'))

const bad = spawnSync(process.execPath, [script, '--json-file', path.join(tmp, 'nope.json')], { encoding: 'utf8' })
t('文件不存在 exit=1', bad.status === 1, String(bad.status))
const noarg = spawnSync(process.execPath, [script], { encoding: 'utf8' })
t('缺参数 exit=2', noarg.status === 2, String(noarg.status))

fs.rmSync(tmp, { recursive: true, force: true })
console.log(`\n  longrun-report: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
