import assert from 'node:assert'
import { buildFeature, featureFromMap } from '../brain/feature.mjs'
import { chooseGoal, utilities, phaseOf, weightMultiplier } from '../brain/goals.mjs'
import { checkReflex } from '../brain/reflex.mjs'
import { decide, riskGate } from '../brain/decide.mjs'

const base = featureFromMap({ hp: 20, food: 20, hostileDist: 999, playerDist: 999, light: 15 })
const f = (patch) => ({ ...base, ...patch })

// L0 反射顺序/条件
assert.equal(checkReflex(f({ y: -70 }))?.name, 'void_fall')
assert.equal(checkReflex(f({ inWater: true, y: 50 }))?.name, 'drowning')
assert.equal(checkReflex(f({ below: 'lava' }))?.name, 'lava_below')
assert.equal(checkReflex(f({ hp: 8, foodItems: 2, food: 10, hostileDist: 8 }))?.name, 'low_hp_eat')
assert.equal(checkReflex(f({ hp: 5, hostileDist: 4 }))?.name, 'critical_hp')
assert.equal(checkReflex(f({ food: 8, foodItems: 1 }))?.name, 'hungry')
assert.equal(checkReflex(f({ hp: 12, food: 10, foodItems: 0, hostileDist: 9, isNight: false }))?.name, 'low_hp_hunt')
assert.equal(checkReflex(base), null)

// L1 目标选择
assert.equal(chooseGoal(f({ logs: 0, failed: {} })).goal, 'gather_wood')
assert.equal(chooseGoal(f({ logs: 8, baseDist: 50 })).goal, 'return_home')
assert.equal(chooseGoal(f({ logs: 8, playerDist: 3, playerName: 'Tester' })).goal, 'follow_player')
assert.equal(chooseGoal(f({ logs: 8, hostileDist: 20 })).goal, 'idle')
assert.equal(chooseGoal(f({ isNight: true, light: 0, hostileDist: 5 })).goal, 'shelter')

// 日程：早上 gather_wood ×1.25；夜里 mine_iron ×0.5（子集里用权重函数直接验证）
assert.equal(phaseOf(2000), 'morning')
assert.equal(weightMultiplier('morning', 'gather_wood'), 1.25)
assert.equal(weightMultiplier('night', 'mine_iron'), 0.5)
const u1 = utilities(f({ logs: 0 }), { phase: 'morning' }).gather_wood
const u0 = utilities(f({ logs: 0 })).gather_wood
assert.ok(Math.abs(u1 / u0 - 1.25) < 1e-9)

// 风险门
assert.equal(riskGate(f({}), 'gather_wood'), null)
assert.equal(riskGate(f({ hp: 7, foodItems: 1 }), 'gather_wood').type, 'eat')
assert.equal(riskGate(f({ hp: 7, foodItems: 0, baseDist: 50 }), 'gather_wood').type, 'goto_home')
assert.equal(riskGate(f({ hp: 7, foodItems: 0, baseDist: 0 }), 'gather_wood').type, 'wait')

// 目标承诺
const now = 100000
const committed = decide(f({ logs: 8 }), {
  currentGoal: 'gather_wood', goalSince: now - 1000, now, minCommitMs: 4000,
})
assert.equal(committed.goal, 'gather_wood')
const expired = decide(f({ logs: 8 }), {
  currentGoal: 'gather_wood', goalSince: now - 5000, now, minCommitMs: 4000,
})
assert.equal(expired.goal, 'idle')

// observation → feature
const obs = {
  self: { name: 'Sakura', hp: 18, food: 17, pos: [1, 64, 2], inWater: false, below: 'grass_block', light: 12 },
  world: { isNight: false, light: 12, dayTime: 6000 },
  inventory: { oak_log: 3, cobblestone: 5, cooked_beef: 2, stone_pickaxe: 1, oak_planks: 4 },
  entities: [
    { name: 'Tester', isPlayer: true, dist: 5, pos: [3, 64, 2] },
    { name: 'zombie', isPlayer: false, category: 'hostile', dist: 9, pos: [8, 64, 2] },
  ],
  chat: [],
  capabilities: [],
  alive: true,
}
const of = buildFeature(obs, { home: { x: 0, z: 0 }, idleSecs: 3, failed: {} })
assert.equal(of.hp, 18)
assert.equal(of.food, 17)
assert.equal(of.logs, 3)
assert.equal(of.cobble, 5)
assert.equal(of.foodItems, 2)
assert.equal(of.pickaxe, 1)
assert.equal(of.playerDist, 5)
assert.equal(of.hostileDist, 9)
assert.equal(of.below, 'grass_block')
assert.equal(of.baseDist, Math.hypot(1, 2))

console.log('brain.test: PASS')
