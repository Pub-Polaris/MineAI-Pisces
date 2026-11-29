/**
 * state-encoder.mjs — C1 抽象状态编码
 *
 * 为什么要有它：原来决策机直接吃 JSON，规则里到处是 `f.inv.logs < 8` 这种手写判断。
 * 换成固定长度的数值向量后：
 *   · 搜索/规划器能直接算代价
 *   · 策略模型能直接前向
 *   · 行为克隆能直接把样本喂进网络
 *   · 同一局面两次编码必须完全一致（可复现、可做键值缓存）
 *
 * 设计约束：
 *   · **纯函数**，不读文件、不读时间、不联网
 *   · 所有数值先归一化到大致 [0,1] / [-1,1]，避免训练时尺度失衡
 *   · 缺失值用 -1（不是 0），这样模型能区分"没有"和"零"
 */

// 🔴 单一来源：物品/生物词汇表只在 vocab.mjs 定义一次。
//    之前这里和 mc-player/brain.mjs 各写一份，已经分叉过（'planks' vs 'oak_planks'）。
export { KEY_ITEMS, TOOL_TIERS, HOSTILE } from './vocab.mjs'
import { KEY_ITEMS, TOOL_TIERS, HOSTILE } from './vocab.mjs'

/** 脚下方块归类（one-hot） */
const BELOW_CLASSES = ['solid', 'water', 'lava', 'air', 'other']

/** 资源可达性要看的类别 */
const REACH_KEYS = ['log', 'stone', 'coal', 'iron_ore', 'water', 'lava', 'crafting_table', 'bed']

/** 归一化上限（对数刻度，避免雪球效应） */
const invNorm = (n) => (n <= 0 ? 0 : Math.min(1, Math.log1p(n) / Math.log(65)))

function blockPath(id) {
  return String(id || '').replace(/^minecraft:/, '')
}

function belowClass(name) {
  const n = blockPath(name)
  if (!n) return 'other'
  if (/water/.test(n)) return 'water'
  if (/lava/.test(n)) return 'lava'
  if (/^(air|cave_air|void_air)$/.test(n)) return 'air'
  if (/(grass_block|dirt|stone|sand|gravel|cobblestone|deepslate|snow|netherrack|end_stone)/.test(n)) return 'solid'
  return 'other'
}

/* ------------------------------------------------------------- 特征布局 --- */

export const LAYOUT = (() => {
  const parts = []
  const add = (name, size, labels = null) => parts.push({ name, size, labels, offset: 0 })
  add('self', 8, ['hp', 'food', 'y', 'onGround', 'inWater', 'isNight', 'daySin', 'dayCos'])
  add('inventory', KEY_ITEMS.length, KEY_ITEMS)
  add('tools', TOOL_TIERS.length * 2, TOOL_TIERS.flatMap((t) => [`${t}_pickaxe`, `${t}_sword`]))
  add('food', 2, ['foodCount', 'foodIsFoodLike'])
  add('threat', 5, ['nearestHostileDist', 'hostileCount', 'lowHp', 'hostileAdjacent', 'safeToAct'])
  add('env', BELOW_CLASSES.length + 3, [...BELOW_CLASSES, 'light', 'skyAccess', 'isRaining'])
  add('reach', REACH_KEYS.length, REACH_KEYS)
  add('spatial', 6, ['x', 'z', 'distToOrigin', 'yawSin', 'yawCos', 'pitch'])
  add('goal', 6, ['goalIdle', 'goalWood', 'goalStone', 'goalShelter', 'progress', 'elapsed'])

  let off = 0
  for (const p of parts) {
    p.offset = off
    off += p.size
  }
  return { parts, dim: off }
})()

export const FEATURE_DIM = LAYOUT.dim

/* ------------------------------------------------------------------ 编码 --- */

/**
 * 把 mod 上报的快照编码成抽象状态。
 * @param {object} snap  mod 上报的 state（player/inventory/blocks/entities/...）
 * @param {object} goal  { type, progress, elapsedMs }
 * @returns {{vec: Float32Array, named: object, hash: string, dim: number}}
 */
export function encodeAbstractState(snap, goal = {}) {
  const vec = new Float32Array(FEATURE_DIM).fill(-1) // -1 = 未知
  const named = {}
  const p = (snap && snap.player) || {}
  const set = (section, label, value) => {
    const part = LAYOUT.parts.find((x) => x.name === section)
    const i = part.labels ? part.labels.indexOf(label) : 0
    const idx = part.offset + (part.labels ? Math.max(0, i) : 0)
    vec[idx] = Number.isFinite(value) ? value : -1
    named[`${section}.${label}`] = vec[idx]
  }

  // ── self ──
  const dayTime = Number(snap && snap.dayTime) || 0
  const dayPhase = (dayTime % 24000) / 24000
  set('self', 'hp', (Number(p.health) || 0) / 20)
  set('self', 'food', (Number(p.food) || 0) / 20)
  set('self', 'y', (Number(p.y) || 0) / 128)
  set('self', 'onGround', p.onGround ? 1 : 0)
  set('self', 'inWater', p.inWater ? 1 : 0)
  set('self', 'isNight', dayTime % 24000 > 13000 && dayTime % 24000 < 23000 ? 1 : 0)
  set('self', 'daySin', Math.sin(dayPhase * Math.PI * 2))
  set('self', 'dayCos', Math.cos(dayPhase * Math.PI * 2))

  // ── inventory ──
  const counts = {}
  for (const it of (snap && snap.inventory) || []) {
    const n = blockPath(it.item)
    counts[n] = (counts[n] || 0) + (Number(it.count) || 0)
  }
  // 原木/木板合并成"任意种类"也算——否则 oak 和 birch 会被当成两回事
  const logTotal = Object.entries(counts).filter(([k]) => /_log$/.test(k)).reduce((s, [, v]) => s + v, 0)
  const plankTotal = Object.entries(counts).filter(([k]) => /_planks$/.test(k)).reduce((s, [, v]) => s + v, 0)

  for (const item of KEY_ITEMS) {
    let n = counts[item] || 0
    if (/_log$/.test(item)) n = item === 'oak_log' ? logTotal : 0
    else if (/_planks$/.test(item)) n = item === 'oak_planks' ? plankTotal : 0
    const v = invNorm(n)
    set('inventory', item, v)
    named[`inv.${item}`] = n
  }

  // ── tools（有即 1，没有 0）──
  for (const t of TOOL_TIERS) {
    set('tools', `${t}_pickaxe`, counts[`${t}_pickaxe`] > 0 ? 1 : 0)
    set('tools', `${t}_sword`, counts[`${t}_sword`] > 0 ? 1 : 0)
  }
  const foodCount = ['bread', 'cooked_beef', 'cooked_chicken', 'apple', 'carrot', 'potato']
    .reduce((s, k) => s + (counts[k] || 0), 0)
  set('food', 'foodCount', invNorm(foodCount))
  set('food', 'foodIsFoodLike', foodCount > 0 ? 1 : 0)

  // ── threat ──
  let nearestHostile = 999
  let hostileCount = 0
  for (const e of (snap && snap.entities) || []) {
    const t = blockPath(e.type)
    if (!HOSTILE.has(t)) continue
    hostileCount += 1
    if (Number(e.dist) < nearestHostile) nearestHostile = Number(e.dist)
  }
  const hp = Number(p.health) || 0
  set('threat', 'nearestHostileDist', nearestHostile === 999 ? 1 : Math.min(1, nearestHostile / 32))
  set('threat', 'hostileCount', Math.min(1, hostileCount / 8))
  set('threat', 'lowHp', hp <= 6 ? 1 : 0)
  set('threat', 'hostileAdjacent', nearestHostile <= 4 ? 1 : 0)
  set('threat', 'safeToAct', nearestHostile > 12 && hp > 10 ? 1 : 0)
  named['threat.nearestHostileRaw'] = nearestHostile

  // ── env ──
  const blocks = (snap && snap.blocks) || {}
  const cls = belowClass(blocks.below)
  for (const c of BELOW_CLASSES) set('env', c, cls === c ? 1 : 0)
  // 客户端拿不到光照，用 -1 表示未知
  set('env', 'light', typeof blocks.light === 'number' ? blocks.light / 15 : -1)
  set('env', 'skyAccess', /^(air|short_grass|tall_grass)$/.test(blockPath(blocks.above)) ? 1 : 0)
  set('env', 'isRaining', snap && snap.isRaining ? 1 : 0)
  named['env.belowName'] = blockPath(blocks.below)

  // ── reach（最近的可达资源距离；没有就是 1）──
  const near = (blocks && blocks.near) || []
  for (const key of REACH_KEYS) {
    const best = near
      .filter((b) => {
        const id = blockPath(b.id)
        if (key === 'log') return /_log$/.test(id)
        if (key === 'stone') return /^(stone|cobblestone|deepslate|andesite|diorite|granite|tuff)$/.test(id)
        if (key === 'coal') return /coal_ore/.test(id)
        if (key === 'iron_ore') return /iron_ore/.test(id)
        return id === key
      })
      .reduce((m, b) => Math.min(m, Number(b.d) || 999), 999)
    set('reach', key, best === 999 ? 1 : Math.min(1, best / 32))
    named[`reach.${key}`] = best
  }

  // ── spatial ──
  const x = Number(p.x) || 0
  const z = Number(p.z) || 0
  const yaw = ((Number(p.yaw) || 0) * Math.PI) / 180
  set('spatial', 'x', Math.max(-1, Math.min(1, x / 256)))
  set('spatial', 'z', Math.max(-1, Math.min(1, z / 256)))
  set('spatial', 'distToOrigin', Math.min(1, Math.hypot(x, z) / 512))
  set('spatial', 'yawSin', Math.sin(yaw))
  set('spatial', 'yawCos', Math.cos(yaw))
  set('spatial', 'pitch', Math.max(-1, Math.min(1, (Number(p.pitch) || 0) / 90)))

  // ── goal ──
  const gtype = String(goal.type || 'idle')
  set('goal', 'goalIdle', gtype === 'idle' ? 1 : 0)
  set('goal', 'goalWood', gtype === 'wood' ? 1 : 0)
  set('goal', 'goalStone', gtype === 'stone' ? 1 : 0)
  set('goal', 'goalShelter', gtype === 'shelter' ? 1 : 0)
  set('goal', 'progress', Math.max(0, Math.min(1, Number(goal.progress) || 0)))
  set('goal', 'elapsed', Math.min(1, (Number(goal.elapsedMs) || 0) / 600000))

  return { vec, named, hash: hashOf(vec), dim: FEATURE_DIM }
}

/* -------------------------------------------------------------- 状态哈希 --- */

/**
 * 把向量量化后哈希，用于「案例记忆」查表。
 * 量化很粗（8 档），目的是让"差不多一样的局面"命中同一条缓存。
 */
export function hashOf(vec, levels = 8) {
  let h = 0x811c9dc5
  for (let i = 0; i < vec.length; i++) {
    const q = Math.round((vec[i] + 1) * (levels / 2)) // [-1,1] → [0,levels]
    h ^= q & 0xff
    h = (h * 0x01000193) >>> 0
  }
  return h.toString(16).padStart(8, '0')
}
