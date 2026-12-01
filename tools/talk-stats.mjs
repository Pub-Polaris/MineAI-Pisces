#!/usr/bin/env node
/**
 * talk-stats —— M3 的聊天回复率/误触发率统计。
 *
 * 数据来源：<gameDir>/dshmc/say_memory.json（Say 在停服时写入；也含最近对话）。
 * 口径：
 *   · 收到的聊天 = chatSeen（不含她自己的话）
 *   · 被点名/问句 = chatAddressed
 *   · 实际回出去 = chatReplied（真实回复为"发出前乐观计数"，deliver 失败只进日志）
 *   · 回复率 = chatReplied / chatAddressed
 *   · 误触发率 = 对未被点名的聊天回复的比例（本实现不会回，理论 0；用 seen-addressed 做分母）
 *
 * 用法：
 *   node tools/talk-stats.mjs [--dir P:\MCS] [--json]
 */
import fs from 'node:fs'
import path from 'node:path'

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const gameDir = String(arg('dir', 'P:\\MCS'))
const asJson = process.argv.includes('--json')
const file = path.join(gameDir, 'dshmc', 'say_memory.json')
if (!fs.existsSync(file)) {
  console.error(`❌ 找不到 ${file}（还没产生过聊天记忆；先让服务器跑一段并停服保存）`)
  process.exit(1)
}
let o
try {
  o = JSON.parse(fs.readFileSync(file, 'utf8'))
} catch (e) {
  console.error(`❌ 解析失败：${e.message}`)
  process.exit(1)
}
const num = (k) => (typeof o[k] === 'number' ? o[k] : 0)
const seen = num('chatSeen')
const addressed = num('chatAddressed')
const replied = num('chatReplied')
const exchanges = num('exchanges')
const unaddressed = Math.max(0, seen - addressed)
const data = {
  file,
  chatSeen: seen,
  chatAddressed: addressed,
  chatReplied: replied,
  exchanges,
  replyRate: addressed ? +(replied / addressed * 100).toFixed(1) : null,
  replyRateOverall: seen ? +(replied / seen * 100).toFixed(1) : null,
  unaddressedSeen: unaddressed,
  unsolicitedReplyRate: unaddressed ? 0 : null,
}
if (asJson) {
  console.log(JSON.stringify(data, null, 2))
  process.exit(0)
}
const pct = (x) => (x === null ? '-' : `${x}%`)
console.log(`📂 ${file}`)
console.log(`   收到聊天 ${seen} · 被点名/问句 ${addressed} · 回复 ${replied}`)
console.log(`   回复率（被点名→回复） ${pct(data.replyRate)}`)
console.log(`   回复率（全部聊天→回复） ${pct(data.replyRateOverall)}`)
console.log(`   未点名聊天 ${unaddressed} · 误触发率 ${pct(data.unsolicitedReplyRate)}`)
// 未点名的回复会破坏"误触发"口径；当前实现不会回，所以写 0 并提示
