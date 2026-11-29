/**
 * client-encoder.mjs — 把 mod 上报的客户端快照编码成与 brain.mjs 同形状的特征。
 *
 * 从 mc-player/index.js 抽出来的第一个模块（那个文件 2282 行）。
 * 纯函数：只依赖词汇表 + 传入的快照/base，不碰插件上下文。
 */

import { KEY_ITEMS, HOSTILE } from './vocab.mjs'

export function encodeClientFeatures(st, base = null) {
  const p = (st && st.player) || {}
  const counts = {}
  for (const n of KEY_ITEMS) counts[n] = 0
  for (const it of (st && st.inventory) || []) {
    const name = String(it.item || '').replace('minecraft:', '')
    if (counts[name] !== undefined) counts[name] += it.count || 0
  }
  const logs = KEY_ITEMS.filter((n) => n.endsWith('_log')).reduce((s, n) => s + counts[n], 0)

  let hostile = { kind: null, dist: 999, dx: 0, dz: 0 }
  let nearPlayer = { dist: 999, dx: 0, dz: 0, name: null }
  for (const e of (st && st.entities) || []) {
    const t = String(e.type || '').replace('minecraft:', '')
    const dx = (e.x || 0) - (p.x || 0)
    const dz = (e.z || 0) - (p.z || 0)
    if (e.player) {
      if (e.dist < nearPlayer.dist) nearPlayer = { dist: e.dist, dx, dz, name: e.player }
    } else if (HOSTILE.has(t) && e.dist < hostile.dist) {
      hostile = { kind: t, dist: e.dist, dx, dz }
    }
  }

  // 基地只由 mc_task setbase 设置，这里不做任何自动推导
  const dayTime = Number((st && st.dayTime) || 0)
  const below = String((st && st.blocks && st.blocks.below) || '').replace('minecraft:', '')
  const above = String((st && st.blocks && st.blocks.above) || '').replace('minecraft:', '')

  return {
    hp: p.health ?? 20,
    food: p.food ?? 20,
    y: p.y ?? 0,
    onGround: Boolean(p.onGround),
    inWater: Boolean(p.inWater),
    isNight: dayTime > 13000 && dayTime < 23000,
    timeOfDay: dayTime,
    // 客户端拿不到光照等级，给 -1；依赖光照的规则因此不会触发
    light: -1,
    inv: {
      logs,
      cobble: counts.cobblestone,
      // 🔴 1.13+ 没有叫 "planks" 的物品，是 oak_planks / birch_planks…，
      //    原来读 counts.planks 永远得 0。
      planks: KEY_ITEMS.filter((n) => n.endsWith('_planks')).reduce((s, n) => s + counts[n], 0),
      sticks: counts.stick,
      coal: counts.coal,
      charcoal: counts.charcoal,
      torch: counts.torch,
      table: counts.crafting_table,
      furnace: counts.furnace,
      ironIngot: counts.iron_ingot,
      ironOre: counts.iron_ore,
  pickaxe: counts.wooden_pickaxe + counts.stone_pickaxe,
    // 分开记：只有"有镐"判断不出"该升级了"
    woodenPickaxe: counts.wooden_pickaxe,
    stonePickaxe: counts.stone_pickaxe,
      food: counts.bread + counts.cooked_beef + counts.cooked_chicken + counts.apple,
    },
    counts,
    hostile,
    player: nearPlayer,
    below,
above,
    base: base ? { dist: Math.hypot((p.x || 0) - base.x, (p.z || 0) - base.z), x: base.x, z: base.z }
      : null,
    // 兼容旧字段名
    get home() {
      return base ? { dist: Math.hypot((p.x || 0) - base.x, (p.z || 0) - base.z), x: base.x, z: base.z }
        : null
    },
  }
}

/** 兼容：以前是 index.js 内部的函数 */
export default encodeClientFeatures