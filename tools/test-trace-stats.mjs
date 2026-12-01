#!/usr/bin/env node
/**
 * test-trace-stats —— 用临时 fixture 验证 trace-stats / trace-dataset 的统计口径。
 *
 * 不依赖 Minecraft、不写仓库文件；CI 可以跑。
 *   node tools/test-trace-stats.mjs
 */

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')

let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) {
    pass++
  } else {
    fail++
    console.log(`  FAIL ${name}${detail ? '  (' + detail + ')' : ''}`)
  }
}

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'trace-fixture-'))
const traceDir = path.join(tmp, 'world')
fs.mkdirSync(traceDir, { recursive: true })

const base = 1_700_000_000_000
const day = (extra) => ({ k: 'decision', v: 1, t: base, tick: 1, pos: [0, 70, 0], hp: 20, food: 17, goal: 'idle', action: 'WANDER', basis: 'rule', feature: { y: 70, hp: 20, food: 17, hostileDist: 999, isNight: false, light: 12, ...extra } })
const nightAtk = (t) => ({ k: 'decision', v: 1, t, tick: 10, pos: [0, 70, 0], hp: 8, food: 12, goal: 'survive', action: 'ATTACK', basis: 'rule', feature: { y: 70, hp: 8, food: 12, hostileDist: 2.0, isNight: true, light: 3 } })
const ok = (t, action, goal) => ({ k: 'result', v: 1, t, tick: 11, goal, action, ok: true, reason: null, tookMs: 10, moved: 1.0, arrived: false })
const bad = (t, action, goal, reason) => ({ k: 'result', v: 1, t, tick: 12, goal, action, ok: false, reason, tookMs: 5, moved: 0, arrived: false })

const rows = [
  day({}),
  ok(base + 500, 'WANDER', 'idle'),
  { k: 'beat', v: 1, t: base + 600, goal: 'idle', dropped: 0 },
  nightAtk(base + 1000),
  bad(base + 1500, 'ATTACK', 'survive', 'attack-no-effect'),
  nightAtk(base + 2000),
  bad(base + 2500, 'ATTACK', 'survive', 'no-path'),
  nightAtk(base + 2600),
  bad(base + 2700, 'ATTACK', 'survive', 'no-path'),
  { k: 'event', v: 1, t: base + 3000, type: 'respawn', data: { hp: 20 } },
]
fs.writeFileSync(path.join(traceDir, 'trace-test.jsonl'),
  rows.map((r) => JSON.stringify(r)).join('\n') + '\n', 'utf8')

function run(script, args) {
  const r = spawnSync(process.execPath, [path.join(HERE, script), ...args], { encoding: 'utf8' })
  return { code: r.status, out: r.stdout || '', err: r.stderr || '' }
}

const stats = run('trace-stats.mjs', ['--dir', traceDir, '--json'])
let s = null
try { s = JSON.parse(stats.out) } catch {}
t('trace-stats 能跑', stats.code === 0, stats.err.slice(0, 120))
t('trace-stats 是合法 JSON', s !== null)
if (s) {
  t('决策数 = 4', s.decisions === 4, String(s.decisions))
  t('结果数 = 4', s.results === 4, String(s.results))
  t('攻击质量：1 次不掉血', s.attack && s.attack.noEffect === 1, JSON.stringify(s.attack))
  t('死亡/重生 = 1', s.deaths === 1, String(s.deaths))
t('卡死：最长连续 no-path = 2', s.stuck && s.stuck.maxStreak === 2, JSON.stringify(s.stuck))
  t('no-path 总数 = 2', s.stuck && s.stuck.total === 2, String(s.stuck && s.stuck.total))
  t('夜里决策 = 3', s.dayNight && s.dayNight.night.decisions === 3, JSON.stringify(s.dayNight))
  t('白天的 1 条成功', s.dayNight && s.dayNight.day.results === 1, JSON.stringify(s.dayNight))
}

const ds = run('trace-dataset.mjs', ['--dir', traceDir, '--json'])
let d = null
try { d = JSON.parse(ds.out) } catch {}
t('trace-dataset 能跑', ds.code === 0, ds.err.slice(0, 120))
t('trace-dataset 是合法 JSON', d !== null)
if (d) {
  t('样本数 = 4', d.samples === 4, String(d.samples))
  t('ok 1 / fail 3', d.labeledOk === 1 && d.labeledFail === 3, JSON.stringify({ o: d.labeledOk, f: d.labeledFail }))
  t('夜里样本 = 3', d.nightSamples === 3, String(d.nightSamples))
  t('特征里含 hostileDist', (d.featureKeys || []).includes('hostileDist'), (d.featureKeys || []).join(','))
}

// --out 写盘能读回
const outFile = path.join(tmp, 'dataset.jsonl')
const ds2 = run('trace-dataset.mjs', ['--dir', traceDir, '--out', outFile, '--json'])
t('--out 写盘', ds2.code === 0 && fs.existsSync(outFile), ds2.err.slice(0, 120))
if (fs.existsSync(outFile)) {
  const lines = fs.readFileSync(outFile, 'utf8').trim().split('\n')
  t('写盘行数 = 4', lines.length === 4, String(lines.length))
  try {
    const one = JSON.parse(lines[0])
    t('样本含 state/goal/action/result',
      !!one.state && !!one.goal && !!one.action && !!one.result)
  } catch {
    t('样本是合法 JSON 行', false)
  }
}

fs.rmSync(tmp, { recursive: true, force: true })
console.log(`\n  trace-tools: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
