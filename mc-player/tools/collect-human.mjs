#!/usr/bin/env node
/**
 * collect-human.mjs — 采集真实玩家的操作轨迹（计划 §6，方案 A）
 *
 * 原理：另开一个 mineflayer 观察者连同一个服务器，按固定频率读**目标玩家实体**的
 * `yaw/pitch/position`。mineflayer 会从位置包解析其他实体的朝向
 * （mineflayer/lib/plugins/entities.js → conv.fromNotchianYaw），所以**不需要 mod、
 * 不需要管理员、不需要输入钩子**。
 *
 * 能学到什么：转头角速度分档、加减速曲线、犹豫时长、走路时的视线扫动、挖掘节奏。
 * 学不到什么：鼠标原始增量、精确点击时刻（挖掘只能从方块消失间接推断）。
 *
 * 用法：
 *   node tools/collect-human.mjs --target Public_Polaris
 *   node tools/collect-human.mjs --target Public_Polaris --port 25565 --hz 20
 *
 * 输出：<out>/human-samples-YYYYMMDD-HH.jsonl，仅姿态有变化时落盘。
 */

import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import { pathToFileURL } from 'node:url'

/* ------------------------------------------------------------ 参数解析 --- */

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const TARGET = String(arg('target', 'Public_Polaris'))
const HOST = String(arg('host', '127.0.0.1'))
const PORT = Number(arg('port', 25565))
const VERSION = arg('version', '1.21.1')
const HZ = Math.max(5, Math.min(60, Number(arg('hz', 20))))
const OUT = String(arg('out', path.join(process.cwd(), '.data', 'human')))
const USERNAME = String(arg('username', 'DSHWatcher'))
const NEAR = Number(arg('near', 8)) // 判定"谁挖了方块"的半径

/* -------------------------------------------------------------- 依赖解析 --- */

function depBases() {
  const bases = []
  if (process.env.DSH_PROFILE_DIR) {
    bases.push(path.join(process.env.DSH_PROFILE_DIR, 'vendor', 'mc-deps', 'node_modules', '_r.js'))
    bases.push(path.join(process.env.DSH_PROFILE_DIR, 'node_modules', '_r.js'))
  }
  const home = process.env.DSH_HOME || path.join(process.env.USERPROFILE || process.env.HOME || '.', '.dsh')
  try {
    const root = path.join(home, 'profiles')
    bases.push(path.join(root, 'index.js'))
    for (const e of fs.readdirSync(root, { withFileTypes: true })) {
      if (!e.isDirectory() || e.name === 'node_modules') continue
      bases.push(path.join(root, e.name, 'index.js'))
      bases.push(path.join(root, e.name, 'vendor', 'mc-deps', 'node_modules', '_r.js'))
    }
  } catch {
    /* ignore */
  }
  bases.push(path.join(process.cwd(), 'node_modules', '_r.js'))
  return [...new Set(bases)]
}

async function loadDep(id) {
  for (const base of depBases()) {
    try {
      const r = createRequire(base).resolve(id)
      const m = await import(pathToFileURL(r).href)
      return m.default ?? m
    } catch {
      /* next */
    }
  }
  throw new Error(`解析不到 ${id}（应在 profile 的 vendor/mc-deps 下）`)
}

/* ---------------------------------------------------------------- 输出 --- */

fs.mkdirSync(OUT, { recursive: true })

let stream = null
let shard = null
function ensureStream() {
  const d = new Date()
  const s = `${d.getFullYear()}${String(d.getMonth() + 1).padStart(2, '0')}${String(d.getDate()).padStart(2, '0')}-${String(d.getHours()).padStart(2, '0')}`
  if (s !== shard) {
    stream?.end()
    shard = s
    stream = fs.createWriteStream(path.join(OUT, `human-samples-${s}.jsonl`), { flags: 'a' })
    console.log(`[collect] 写入 ${path.join(OUT, `human-samples-${s}.jsonl`)}`)
  }
  return stream
}

function write(rec) {
  try {
    ensureStream().write(JSON.stringify(rec) + '\n')
  } catch {
    /* ignore */
  }
}

/* ------------------------------------------------------------------ 主流程 --- */

const mineflayer = await loadDep('mineflayer')

const bot = mineflayer.createBot({
  host: HOST,
  port: PORT,
  username: USERNAME,
  auth: 'offline',
  ...(VERSION ? { version: VERSION } : {}),
})

let prev = null
let samples = 0
let events = 0

bot.on('spawn', () => console.log(`[collect] 已连接，等待目标玩家 ${TARGET} 出现…`))
bot.on('error', (e) => console.log('[collect] 错误:', (e && e.message) || e))
bot.on('kicked', (r) => console.log('[collect] 被踢:', r))
bot.on('end', () => {
  console.log(`[collect] 连接结束。共采 ${samples} 帧、${events} 个事件`)
  stream?.end()
  process.exit(0)
})

// 挖掘事件：方块变成空气，且离目标很近 → 记一次 dig_end
bot.on('blockUpdate', (oldBlock, newBlock) => {
  try {
    if (!newBlock || !/air/.test(newBlock.name)) return
    const ent = bot.players?.[TARGET]?.entity
    if (!ent || !ent.position) return
    const d = ent.position.distanceTo(newBlock.position)
    if (d > NEAR) return
    events += 1
    write({
      t: Date.now(),
      event: 'dig_end',
      block: oldBlock?.name ?? null,
      x: newBlock.position.x,
      y: newBlock.position.y,
      z: newBlock.position.z,
      dist: +d.toFixed(2),
    })
  } catch {
    /* ignore */
  }
})

setInterval(() => {
  const ent = bot.players?.[TARGET]?.entity
  if (!ent || !ent.position) return
  const cur = {
    yaw: +Number(ent.yaw ?? 0).toFixed(4),
    pitch: +Number(ent.pitch ?? 0).toFixed(4),
    x: +ent.position.x.toFixed(2),
    y: +ent.position.y.toFixed(2),
    z: +ent.position.z.toFixed(2),
    onGround: Boolean(ent.onGround),
  }
  // 只在有变化时落盘，静止不写
  if (
    prev &&
    prev.yaw === cur.yaw &&
    prev.pitch === cur.pitch &&
    prev.x === cur.x &&
    prev.y === cur.y &&
    prev.z === cur.z &&
    prev.onGround === cur.onGround
  ) {
    return
  }
  const rec = { t: Date.now(), event: 'pose', ...cur }
  if (prev) {
    // 顺带把角速度算出来，分析时不用再算
    let dyaw = cur.yaw - prev.yaw
    while (dyaw > Math.PI) dyaw -= Math.PI * 2
    while (dyaw < -Math.PI) dyaw += Math.PI * 2
    const dt = (rec.t - prev.t) / 1000
    if (dt > 0) {
      rec.yawRate = +(dyaw / dt).toFixed(3)
      rec.pitchRate = +((cur.pitch - prev.pitch) / dt).toFixed(3)
    }
  }
  prev = cur
  samples += 1
  write(rec)
}, Math.round(1000 / HZ))

console.log(`[collect] 采样 ${HZ}Hz → ${OUT}；目标玩家 = ${TARGET}`)
