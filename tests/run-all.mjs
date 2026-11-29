#!/usr/bin/env node
/**
 * run-all.mjs — 跑全部单测
 *
 * 用法：node tests/run-all.mjs
 * 退出码：0 全过；1 有失败
 *
 * 配合 tools/check-linkage.mjs 使用：
 *   改完代码 → node tests/run-all.mjs && node tools/check-linkage.mjs
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const files = fs
  .readdirSync(here)
  .filter((f) => f.endsWith('.test.mjs'))
  .sort()

if (!files.length) {
  console.log('没有找到 *.test.mjs')
  process.exit(1)
}

let failed = 0
const summary = []

for (const f of files) {
  const r = spawnSync(process.execPath, [path.join(here, f)], { encoding: 'utf8' })
  const out = (r.stdout || '') + (r.stderr || '')
  const lastLines = out.trim().split('\n').slice(-1)[0] || ''
  const ok = r.status === 0
  if (!ok) failed += 1
  summary.push({ file: f, ok, line: lastLines })
  if (!ok) {
    console.log(`\n❌ ${f}`)
    console.log(out.split('\n').slice(-25).join('\n'))
  }
}

console.log('\n测试汇总')
console.log('─'.repeat(64))
for (const s of summary) {
  console.log(`${s.ok ? '✅' : '❌'} ${s.file.padEnd(26)} ${s.line}`)
}
console.log('─'.repeat(64))
console.log(`${summary.length - failed} / ${summary.length} 套件通过`)
process.exitCode = failed ? 1 : 0
