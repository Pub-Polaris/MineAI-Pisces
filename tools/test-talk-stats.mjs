#!/usr/bin/env node
// test-talk-stats.mjs —— talk-stats 工具的 fixture 自测（临时目录，不碰真实数据）
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'talk-stats-'))
const gameDir = path.join(dir, 'game')
fs.mkdirSync(path.join(gameDir, 'dshmc'), { recursive: true })
fs.writeFileSync(path.join(gameDir, 'dshmc', 'say_memory.json'), JSON.stringify({
  v: 1, exchanges: 3, chatSeen: 10, chatAddressed: 4, chatReplied: 3,
  dialog: ['他：在吗', '樱：在'],
}), 'utf8')

const script = path.join(import.meta.dirname, 'talk-stats.mjs')
let pass = 0
let fail = 0
function t(name, cond, detail = '') {
  if (cond) pass++
  else { fail++; console.log(`  FAIL ${name} ${detail}`) }
}

const r = spawnSync(process.execPath, [script, '--dir', gameDir, '--json'], { encoding: 'utf8' })
t('exit=0', r.status === 0, r.stderr)
let j = null
try { j = JSON.parse(r.stdout) } catch {}
t('输出合法 JSON', j !== null, r.stdout.slice(0, 120))
if (j) {
  t('chatSeen=10', j.chatSeen === 10, JSON.stringify(j))
  t('chatAddressed=4', j.chatAddressed === 4, JSON.stringify(j))
  t('回复率 75%', j.replyRate === 75, JSON.stringify(j))
  t('误触发率 0%', j.unsolicitedReplyRate === 0, JSON.stringify(j))
}
const missing = spawnSync(process.execPath, [script, '--dir', path.join(dir, 'nope'), '--json'], { encoding: 'utf8' })
t('文件不存在 exit=1', missing.status === 1, String(missing.status))

fs.rmSync(dir, { recursive: true, force: true })
console.log(`\n  talk-stats: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
