/**
 * 观察 → Feature（与 Java `com.dshmc.brain.Feature` 对齐）
 *
 * 只做纯映射；不碰决策。这样 Java 服务端和 Mineflayer 客户端可以共用同一套目标公式。
 */
export const FOOD_ITEMS = new Set([
  'bread', 'cooked_beef', 'cooked_porkchop', 'cooked_mutton', 'cooked_chicken',
  'cooked_rabbit', 'cooked_cod', 'cooked_salmon', 'baked_potato', 'apple',
  'carrot', 'golden_apple', 'beef', 'porkchop', 'mutton', 'chicken', 'rabbit',
  'cod', 'salmon', 'potato',
])

const HOSTILE_NAMES = [
  'zombie', 'skeleton', 'creeper', 'spider', 'enderman', 'witch', 'slime',
  'phantom', 'drowned', 'husk', 'stray', 'pillager', 'vindicator', 'ravager',
]

export function stripId(id) {
  return String(id || '').replace(/^minecraft:/, '')
}

function countById(inv, predicate) {
  let n = 0
  for (const [id, count] of Object.entries(inv || {})) {
    if (predicate(stripId(id))) n += count
  }
  return n
}

function nearest(entities, predicate, fallback = 999) {
  let best = fallback
  for (const e of entities || []) {
    if (!predicate(e)) continue
    if (e.dist < best) best = e.dist
  }
  return best
}

export function isHostile(e) {
  if (!e) return false
  if (e.category === 'hostile') return true
  const name = String(e.name || '').toLowerCase()
  return HOSTILE_NAMES.some((n) => name.includes(n))
}

export function isAnimal(e) {
  if (!e) return false
  if (e.category === 'animal') return true
  const name = String(e.name || '').toLowerCase()
  return ['cow', 'pig', 'sheep', 'chicken', 'rabbit'].some((n) => name.includes(n))
}

export function buildFeature(obs, state = {}) {
  const self = obs?.self || {}
  const inv = obs?.inventory || {}
  const entities = obs?.entities || []
  const pos = Array.isArray(self.pos) ? self.pos : [0, 70, 0]
  const home = state.home || { x: 0, z: 0 }
  const baseDist = Math.hypot(pos[0] - home.x, pos[2] - home.z)
  const dayTime = obs?.world?.dayTime
  const isNight = typeof obs?.world?.isNight === 'boolean'
    ? obs.world.isNight
    : (typeof dayTime === 'number' && dayTime >= 13000 && dayTime < 23000)

  const player = entities
    .filter((e) => e.isPlayer && e.name !== self.name)
    .sort((a, b) => a.dist - b.dist)[0]

  return {
    y: pos[1],
    inWater: Boolean(self.inWater),
    below: self.below || 'air',
    hp: Number(self.hp ?? 20),
    food: Number(self.food ?? 20),
    hostileDist: nearest(entities, isHostile),
    foodItems: countById(inv, (id) => FOOD_ITEMS.has(id)),
    logs: countById(inv, (id) => id.endsWith('_log') || id.endsWith('_stem')),
    cobble: countById(inv, (id) => id === 'cobblestone' || id === 'cobbled_deepslate'),
    table: countById(inv, (id) => id === 'crafting_table'),
    furnace: countById(inv, (id) => id === 'furnace'),
    pickaxe: countById(inv, (id) => id.endsWith('_pickaxe')),
    woodenPickaxe: countById(inv, (id) => id === 'wooden_pickaxe'),
    stonePickaxe: countById(inv, (id) => id === 'stone_pickaxe'),
    toolWorstPercent: state.toolWorstPercent ?? -1,
    planks: countById(inv, (id) => id.endsWith('_planks')),
    sticks: countById(inv, (id) => id === 'stick'),
    coal: countById(inv, (id) => id === 'coal'),
    charcoal: countById(inv, (id) => id === 'charcoal'),
    ironIngot: countById(inv, (id) => id === 'iron_ingot'),
    isNight,
    light: Number(obs?.world?.light ?? self.light ?? -1),
    playerDist: player ? player.dist : 999,
    playerName: player ? player.name : null,
    baseX: home.x,
    baseZ: home.z,
    baseDist,
    idleSecs: state.idleSecs ?? 0,
    failed: { ...(state.failed || {}) },
  }
}

/** trace/fixture 里的 feature map → Feature（字段名已对齐） */
export function featureFromMap(m) {
  const d = {
    y: 70, inWater: false, below: 'air', hp: 20, food: 20, hostileDist: 999,
    foodItems: 0, logs: 0, cobble: 0, table: 0, furnace: 0, pickaxe: 0,
    woodenPickaxe: 0, stonePickaxe: 0, toolWorstPercent: -1, planks: 0,
    sticks: 0, coal: 0, charcoal: 0, ironIngot: 0, isNight: false, light: -1,
    playerDist: 999, playerName: null, baseX: 0, baseZ: 0, baseDist: 0,
    idleSecs: 0, failed: {},
  }
  return { ...d, ...(m || {}) }
}
