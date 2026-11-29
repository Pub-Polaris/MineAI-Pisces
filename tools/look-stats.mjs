#!/usr/bin/env node
/**
 * look-stats —— 统计"真人走路时视线怎么动"（客户端采集器录的 JSONL）。
 *
 * 用法：
 *   node tools/look-stats.mjs [--file %TEMP%\dshmc-look.jsonl]
 *
 * 采集方法（需要用户帮忙）：
 *   1. 用我们的启动器进游戏：node tools/launch-client.mjs ... --record-look
 *   2. 正常走几分钟：平路走、上下坡、挖东西、看四周（不要刻意摆拍）
 *   3. 退出后跑这个脚本，把输出的参数填进 brain/Look.java 的默认值
 *
 * 输出：步行时的 pitch 均值/范围、yaw 变化速率、冲刺比例、以及给 Look 的参数建议。
 */

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'

const arg = (name, def) => {
  const i = process.argv.indexOf(`--${name}`)
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : def
}

const file = arg('file', path.join(os.tmpdir(), 'dshmc-look.jsonl'))
if (!fs.existsSync(file)) {
  console.error(`❌ 没有采集文件：${file}\n   先按文档用 --record-look 进游戏走几分钟`)
  process.exit(1)
}

const rows = []
for (const line of fs.readFileSync(file, 'utf8').split('\n')) {
  if (!line.trim()) continue
  try {
    rows.push(JSON.parse(line))
  } catch { /* skip */ }
}
if (rows.length < 10) {
  console.error(`❌ 样本太少（${rows.length} 行），至少走 30 秒`)
  process.exit(1)
}

const wrap = (d) => {
  let x = d % 360
  if (x > 180) x -= 360
  if (x <= -180) x += 360
  return x
}
const mean = (a) => (a.length ? a.reduce((s, x) => s + x, 0) / a.length : 0)
const std = (a) => {
  if (a.length < 2) return 0
  const m = mean(a)
  return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1))
}

// 只看"走路"的样本
const walking = []
for (let i = 1; i < rows.length; i++) {
  const r = rows[i]
  const dt = (r.t - rows[i - 1].t) / 1000
  if (!r.moving || r.speed < 0.4 || dt <= 0 || dt > 0.5) continue
  walking.push({ ...r, dyaw: wrap(r.yaw - rows[i - 1].yaw), dpitch: r.pitch - rows[i - 1].pitch, dt })
}
if (walking.length < 10) {
  console.error('❌ 走路样本太少：进游戏正常走一会儿（别只站着）')
  process.exit(1)
}

const pitches = walking.map((r) => r.pitch)
const dyaws = walking.map((r) => Math.abs(r.dyaw))
const speeds = walking.map((r) => r.speed)
const sprintRatio = walking.filter((r) => r.sprint).length / walking.length

// 每样本 2 tick ~ 0.1s：换算成"度/秒"
const yawRate = mean(dyaws) / 0.1
const pitchStd = std(pitches)
const pitchMean = mean(pitches)
const pitchMin = Math.min(...pitches)
const pitchMax = Math.max(...pitches)

console.log(`\n📂 ${file}`)
console.log(`   总样本 ${rows.length} · 走路样本 ${walking.length} · 采样约 ${(walking.length * 0.1).toFixed(0)} 秒`)
console.log('\n== 真人走路时的视线 ==')
console.log(`   pitch: 均值 ${pitchMean.toFixed(1)}° 标准差 ${pitchStd.toFixed(1)}° 范围 ${pitchMin.toFixed(0)}°..${pitchMax.toFixed(0)}°`)
console.log(`   yaw  |变化| 平均 ${(mean(dyaws)).toFixed(2)}°/样本 ≈ ${yawRate.toFixed(0)}°/秒`)
console.log(`   速度 平均 ${mean(speeds).toFixed(2)} 格/秒 · 冲刺比例 ${(sprintRatio * 100).toFixed(0)}%`)
console.log('\n== 建议填进 brain/Look.java ==')
console.log(`   walkPitch 基准 ≈ ${pitchMean.toFixed(0)}°，波动 ≈ ${pitchStd.toFixed(0)}°`)
console.log(`   walkYawOffset 幅度 ≈ ${Math.min(20, Math.max(2, mean(dyaws) * 6)).toFixed(0)}°（按 |Δyaw|*6 估）`)
console.log(`   shouldSprint: 真人冲刺占比 ${(sprintRatio * 100).toFixed(0)}%（现在 0 = 路短不跑）`)
console.log('')
