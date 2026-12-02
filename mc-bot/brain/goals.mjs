/**
 * L1 目标层（Java `Goals.java` 的可执行子集）
 *
 * 只实现 C 模式当前能执行的目标：survive / gather_wood / get_food /
 * shelter / follow_player / return_home / idle。
 * 其余目标（craft/mine/smelt/…）留在 Java 服务端；等 M6.4b 再搬。
 */
export const GOALS = [
  'survive',
  'gather_wood',
  'get_food',
  'shelter',
  'follow_player',
  'return_home',
  'idle',
]

export const GOAL_FEATURES = {
  survive: ['hpDeficit', 'foodDeficit', 'hostileNear'],
  gather_wood: ['wantWood'],
  get_food: ['wantFood'],
  shelter: ['wantShelter'],
  follow_player: ['playerNear'],
  return_home: ['wantHome'],
  idle: ['bias'],
}

export const DEFAULT_WEIGHTS = {
  survive: { hpDeficit: 3.0, foodDeficit: 2.5, hostileNear: 2.5 },
  gather_wood: { wantWood: 1.8 },
  get_food: { wantFood: 1.4 },
  shelter: { wantShelter: 2.1 },
  follow_player: { playerNear: 0.5 },
  return_home: { wantHome: 2.4 },
  idle: { bias: 0.05 },
}

export const PREFERRED_MULT = 1.25
export const FORBIDDEN_MULT = 0.5

export function phaseOf(dayTime) {
  const t = ((Number(dayTime) % 24000) + 24000) % 24000
  if (t >= 23000 || t < 1000) return 'dawn'
  if (t < 5000) return 'morning'
  if (t < 9000) return 'day'
  if (t < 13000) return 'evening'
  return 'night'
}

const PREFERRED = {
  dawn: 'return_home',
  morning: 'gather_wood',
  day: null,       // Java 的 day 偏好 mine_iron（本子集没有）
  evening: null,
  night: null,
}

export function weightMultiplier(phase, goal) {
  if (!goal) return 1
  if (phase === 'night' && goal === 'mine_iron') return FORBIDDEN_MULT
  if (phase && PREFERRED[phase] === goal) return PREFERRED_MULT
  return 1
}

function clamp01(x) {
  if (Number.isNaN(x) || !Number.isFinite(x)) return 0
  return Math.max(0, Math.min(1, x))
}

function num(map, key, dflt = 0) {
  const v = map?.[key]
  return typeof v === 'number' ? v : dflt
}

export function goalFeatureVector(f) {
  const w = f || {}
  const hp = w.hp ?? 20
  const food = w.food ?? 20
  const logs = w.logs ?? 0
  const foodItems = w.foodItems ?? 0
  const hostileDist = w.hostileDist ?? 999
  const playerDist = w.playerDist ?? 999
  const isNight = Boolean(w.isNight)
  const light = w.light ?? -1
  const safeToAct = hostileDist > 12 && hp > 10 ? 1 : hostileDist > 6 && hp > 14 ? 0.5 : 0
  const logDeficit = clamp01((8 - logs) / 8)
  const foodItemDeficit = clamp01((3 - foodItems) / 3)
  const hungry = clamp01((14 - food) / 14)
  const dark = light < 0 ? (isNight ? 1 : 0) : clamp01((7 - light) / 7)
  const baseDist = w.baseDist ?? 0
  const deepUnderground = w.y > 0 && w.y < 55
  const wantHome = baseDist > 40 || (deepUnderground && (w.pickaxe ?? 0) <= 0) ? 1 : 0
  const shelterUseful = baseDist > 24 || playerDist < 24 || hostileDist < 12

  return {
    survive: {
      hpDeficit: clamp01((12 - hp) / 9),
      foodDeficit: clamp01((12 - food) / 8),
      hostileNear: hostileDist < 8 ? clamp01(1 - hostileDist / 8) : 0,
    },
    gather_wood: {
      wantWood: clamp01(logDeficit * safeToAct * clamp01(1 - num(w.failed, 'gather_wood') / 4)),
    },
    get_food: { wantFood: clamp01(foodItemDeficit * hungry) },
    shelter: {
      wantShelter: clamp01((isNight ? 1 : 0) * dark * (shelterUseful ? 1 : 0)),
    },
    follow_player: { playerNear: playerDist >= 999 ? 0 : clamp01(1 - playerDist / 12) },
    return_home: { wantHome },
    idle: { bias: 1.0 },
  }
}

export function utilityOf(goal, feats, weights = DEFAULT_WEIGHTS) {
  const spec = GOAL_FEATURES[goal] || []
  const w = weights[goal] || DEFAULT_WEIGHTS[goal] || {}
  const x = feats[goal] || {}
  let u = 0
  for (const k of spec) u += (w[k] || 0) * (x[k] || 0)
  return u
}

export function utilities(f, { weights = DEFAULT_WEIGHTS, phase = null } = {}) {
  const feats = goalFeatureVector(f)
  const out = {}
  for (const g of GOALS) out[g] = utilityOf(g, feats, weights) * weightMultiplier(phase, g)
  return out
}

export function chooseGoal(f, {
  weights = DEFAULT_WEIGHTS, current = null, hysteresis = 0.15, blocked = null, phase = null,
} = {}) {
  const feats = goalFeatureVector(f)
  const scores = utilities(f, { weights, phase })
  if (current && (scores[current] || 0) > 0) scores[current] += hysteresis
  if (blocked && blocked.size) {
    const anyLeft = GOALS.some((g) => !blocked.has(g))
    if (anyLeft) for (const g of blocked) scores[g] = -Infinity
  }
  let best = GOALS[0]
  let bestScore = -Infinity
  for (const g of GOALS) {
    if ((scores[g] ?? -Infinity) > bestScore) {
      bestScore = scores[g]
      best = g
    }
  }
  if (best !== 'idle' && !(bestScore > 0)) {
    const idleScore = scores.idle || 0
    if (!(idleScore > 0) || idleScore <= bestScore) best = 'idle'
  }
  return { goal: best, scores, feats, switched: current != null && current !== best }
}
