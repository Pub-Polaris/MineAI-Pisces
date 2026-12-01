#!/usr/bin/env node
// test-eval-sheet.mjs —— eval-sheet 的 fixture 自测（临时目录，不碰真实数据）
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'eval-sheet-'))
const evalDir = path.join(tmp, 'eval')
fs.mkdirSync(evalDir, { recursive: true })
const items = [
  { id: 'mc-hle-9001', situation: '白天，hp=20', questions: [{ q: 'next_action' }],
    draft_verdict: { current_behavior: 2 } },
  { id: 'mc-hle-9002', situation: '夜里，hp=3', questions: [{ q: 'next_action' }],
    draft_verdict: { current_behavior: 0 } },
]
fs.writeFileSync(path.join(evalDir, 'mc-hle-v9.jsonl'),
  items.map((o) => JSON.stringify(o)).join('\n') + '\n', 'utf8')
const verdicts = path.join(tmp, 'verdicts.jsonl')
fs.writeFileSync(verdicts, [
  JSON.stringify({ id: 'mc-hle-9001', verdict: 2 }),
  JSON.stringify({ id: 'mc-hle-9002', verdict: 1 }),
  JSON.stringify({ id: 'bad-id', verdict: 1 }),
  JSON.stringify({ id: 'mc-hle-9001', verdict: 7 }),
].join('\n') + '\n', 'utf8')

const script = path.join(import.meta.dirname, 'eval-sheet.mjs')
let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) pass++
  else { fail++; console.log(`  FAIL ${name} ${detail}`) }
}

const sheet = spawnSync(process.execPath, [script, '--dir', evalDir, '--out', path.join(tmp, 'sheet.md')], { encoding: 'utf8' })
t('生成工作表 exit=0', sheet.status === 0, sheet.stderr)
const md = fs.existsSync(path.join(tmp, 'sheet.md')) ? fs.readFileSync(path.join(tmp, 'sheet.md'), 'utf8') : ''
t('工作表含两题 id', md.includes('mc-hle-9001') && md.includes('mc-hle-9002'))
t('工作表含档位说明', md.includes('2=像人'))

const sc = spawnSync(process.execPath, [script, '--dir', evalDir, '--score', verdicts, '--json'], { encoding: 'utf8' })
t('打分 exit=0', sc.status === 0, sc.stderr)
let j = null
try { j = JSON.parse(sc.stdout) } catch {}
t('打分输出合法 JSON', j !== null, sc.stdout.slice(0, 120))
if (j) {
  t('坏行 = 2', j.badRows === 2, JSON.stringify(j))
  t('人工题数 = 2', j.scoredCount === 2, JSON.stringify(j.human))
  t('人工像人率 = 50%', j.human.likeHumanRate === 50, JSON.stringify(j.human))
  t('人工可行率 = 100%', j.human.feasibleRate === 100, JSON.stringify(j.human))
  t('AI 草稿像人率 = 50%', j.aiDraft.likeHumanRate === 50, JSON.stringify(j.aiDraft))
}
const bad = spawnSync(process.execPath, [script, '--dir', path.join(tmp, 'nope')], { encoding: 'utf8' })
t('目录不存在 exit=1', bad.status === 1, String(bad.status))

fs.rmSync(tmp, { recursive: true, force: true })
console.log(`\n  eval-sheet: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
