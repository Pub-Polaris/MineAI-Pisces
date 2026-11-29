#!/usr/bin/env node
/**
 * goals.test.mjs — L1 目标选择层单测
 *
 * 重点验三件事：
 *   1. 各典型局面选出「符合直觉」的目标（旧规则的等价性）
 *   2. 滞回（防抖）真的生效
 *   3. 纯函数性质：确定性、特征范围、权重往返
 *
 * 用法：node tests/goals.test.mjs
 */

import {
  chooseGoal,
  goalFeatureVector,
  goalUtilities,
  utilityOf,
  flattenWeights,
  unflattenWeights,
  DEFAULT_WEIGHTS,
  GOALS,
  GOAL_FEATURES,
} from '../brain2/goals.mjs'

let pass = 0
let fail = 0
const t = (name, ok, extra = '') => {
  if (ok) pass += 1
  else fail += 1
  console.log(`  ${ok ? 'OK  ' : 'FAIL'} ${name}${extra ? '  ' + extra : ''}`)
}

console.log('目标选择层单测')
  // ── 回归：1 原木 + 2 木棍 + 工作台 = 已经够做木镐，必须选 craft_tools ──
  // 实测 bug：条件写成 `logs + planks >= 3`，1 原木被判成不够
  // （忘了 1 原木能合成 4 块木板）→ 永远卡在 gather_wood 循环。
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      inv: { logs: 1, planks: 0, sticks: 2, table: 1, pickaxe: 0, cobble: 0, furnace: 1, food: 0 },
    }).goal
    t('1 原木(可做4木板)+2木棍 应该选做工具', g === 'craft_tools', g)
  }
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      inv: { logs: 0, planks: 0, sticks: 2, table: 1, pickaxe: 0, cobble: 0, furnace: 1, food: 0 },
    }).goal
    t('材料真的不够时不选做工具', g !== 'craft_tools', g)
  }

  // ── 回归：有木镐 + 3 圆石 + 工作台 → 应该选"做工具"（升级石镐） ──
  // 以前 wantTools 只判断"有没有镐"，做出木镐后就永远不再升级。
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      inv: { logs: 0, planks: 1, sticks: 0, table: 1, pickaxe: 1,
             woodenPickaxe: 1, stonePickaxe: 0, cobble: 3, furnace: 1, food: 0 },
      // 砍树已经连失败 2 次（现实场景：附近没树了，该转去做工具）
      failed: { gather_wood: 2 },
    }).goal
    t('木镐+3圆石+砍不到树 应该升级工具', g === 'craft_tools', g)
  }
  // 反例：只有木镐、没圆石 → 不该反复做工具
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      inv: { logs: 0, planks: 1, sticks: 0, table: 1, pickaxe: 1,
             woodenPickaxe: 1, stonePickaxe: 0, cobble: 0, furnace: 1, food: 0 },
    }).goal
    t('只有木镐没圆石 不该反复做工具', g !== 'craft_tools', g)
  }

  // ── 回归：工具快坏了（<30%）应该提前做备份 ──
  // 实测：木镐 59 耐久，挖 24 个石头就断，断了之后完全死锁。
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      failed: { gather_wood: 2 },
      inv: { logs: 0, planks: 1, sticks: 0, table: 1, pickaxe: 1,
             woodenPickaxe: 1, stonePickaxe: 0, cobble: 0, furnace: 1, food: 0, toolWorstPercent: 20 },
    }).goal
    t('工具耐久 20% 应该做备份', g === 'craft_tools', g)
  }
  {
    const g = chooseGoal({
      hp: 20, food: 20, isNight: false, light: 15, hostile: { dist: 999 },
      failed: { gather_wood: 2 },
      inv: { logs: 0, planks: 1, sticks: 0, table: 1, pickaxe: 1,
             woodenPickaxe: 1, stonePickaxe: 0, cobble: 0, furnace: 1, food: 0, toolWorstPercent: 80 },
    }).goal
    t('工具耐久 80% 不用做备份', g !== 'craft_tools', g)
  }

  // ── 回归：效用归零的目标不能被滞后奖励钉住 ──
  // 实测：她背包里 crafting_table=1，却 10 分钟选了 265 次 craft_table。
  // 原因：hysteresis 无条件 +0.15，归零的目标被抬到 0.15，压过 idle 的 0.05。
  {
    const inv = { logs: 8, cobble: 34, planks: 3, sticks: 2, table: 1, pickaxe: 1, food: 0, furnace: 1, charcoal: 8 }
    const f = { hp: 20, food: 20, y: 70, isNight: false, light: 15,
      hostile: { dist: 999 }, player: { dist: 999 }, inv }
    const r = chooseGoal(f, { current: 'craft_table' })
    t('已有工作台时不该被 craft_table 钉住', r.goal !== 'craft_table', r.goal)
    t('craft_table 原始效用应为 0', r.scores.craft_table === 0, r.scores.craft_table)
  }

  // ── 回归：所有活都失败被屏蔽时，不能去执行一个效用为 0 的目标 ──
  // 实测：她 10 分钟选了 252 次 craft_table（背包里已有 table=1），什么都不干。
  // 真因：退避把失败目标压成 -Infinity，剩下效用 0 的 craft_table 成为唯一选项。
  {
    const inv = { logs: 8, cobble: 34, planks: 3, sticks: 2, table: 1, pickaxe: 1, food: 0, furnace: 1, charcoal: 8 }
    const f = { hp: 20, food: 20, y: 71, isNight: false, light: 15,
      hostile: { dist: 999 }, player: { dist: 999 }, inv }
    const blocked = new Set(['gather_wood','gather_stone','craft_tools','survive','shelter','get_food'])
    const r = chooseGoal(f, { current: 'craft_table', blocked })
    t('只剩效用为 0 的目标时应闲下来', r.goal === 'idle', r.goal)
  }

  // ── 长期愿望：闲久了就想挖点什么（不依赖缺口） ──
  // 实测：她什么都够时 100% idle，因为目标表里全是"缺了才要"。
  {
    const inv = { logs: 8, cobble: 34, planks: 3, sticks: 2, table: 1, pickaxe: 1, food: 0, furnace: 1, charcoal: 8 }
    const f0 = { hp: 20, food: 20, y: 71, isNight: false, light: 15,
      hostile: { dist: 999 }, player: { dist: 999 }, inv, idleSecs: 0 }
    t('刚干完活 -> 可以闲', chooseGoal(f0).goal === 'idle', chooseGoal(f0).goal)
    t('闲了 60 秒 -> 想做点什么', chooseGoal({ ...f0, idleSecs: 60 }).goal === 'dig_deeper',
      chooseGoal({ ...f0, idleSecs: 60 }).goal)
  }

  // ── "打算"：石头囤够了就想把它用起来 ──
  {
    const base2 = { hp: 20, food: 20, y: 71, isNight: false, light: 15,
      hostile: { dist: 999 }, player: { dist: 999 } }
    const has = chooseGoal({ ...base2, inv: { logs: 6, cobble: 34, table: 1, pickaxe: 2, furnace: 0 } })
    t('34 圆石 + 有台 + 无熔炉 -> 想做熔炉', has.goal === 'craft_furnace', has.goal)
    const done = chooseGoal({ ...base2, inv: { logs: 6, cobble: 34, table: 1, pickaxe: 2, furnace: 1 } })
    t('已经有熔炉就不再做', done.goal !== 'craft_furnace', done.goal)
  }

console.log('─'.repeat(64))

/** 安全基线：白天、满血、无怪、空背包、旁边没人 */
const base = {
  hp: 20, food: 20, y: 70, onGround: true, inWater: false, isNight: false, light: 15,
  below: 'grass_block', above: 'air',
  inv: { logs: 0, cobble: 0, furnace: 1, food: 0, planks: 0, planksTotal: 0 },
  hostile: { kind: null, dist: 999, dx: 0, dz: 0 },
  player: { dist: 999, dx: 0, dz: 0, name: null },
}

/* ---------------------------------------------------------- 典型局面 --- */

{
  const r = chooseGoal(base)
  t('空背包白天 → gather_wood', r.goal === 'gather_wood', r.goal)
}
{
  const r = chooseGoal({ ...base, hp: 5 })
  t('低血 → survive', r.goal === 'survive', r.goal)
}
{
  const r = chooseGoal({ ...base, hp: 5, hostile: { kind: 'zombie', dist: 8, dx: 1, dz: 0 } })
  t('低血+怪近 → survive', r.goal === 'survive', r.goal)
}
{
  const r = chooseGoal({ ...base, isNight: true, light: -1 })
  t('黑夜且光照未知 → shelter', r.goal === 'shelter', r.goal)
}
{
  const r = chooseGoal({ ...base, isNight: true, light: 15 })
  t('黑夜但有灯 → 不躲（继续干活）', r.goal !== 'shelter', r.goal)
}
{
  const r = chooseGoal({ ...base, inv: { ...base.inv, logs: 8, cobble: 16, furnace: 1, food: 3, table: 1, pickaxe: 1 } })
  t('资源都够 → idle', r.goal === 'idle', r.goal)
}
{
  const r = chooseGoal({ ...base, inv: { ...base.inv, logs: 8, table: 1, pickaxe: 1 } })
  t('木头够了缺石头 → gather_stone', r.goal === 'gather_stone', r.goal)
}
{
  const r = chooseGoal({ ...base, food: 6, inv: { ...base.inv, logs: 8, table: 1, pickaxe: 1 } })
  t('饿且有食物 → 仍靠 survive/get_food 一侧', ['survive', 'get_food'].includes(r.goal), r.goal)
}

/* -------------------------------------------------------------- 滞回 --- */

{
  // 造一个平局：gather_wood 与 follow_player 各 1.0
  const w = unflattenWeights(
    { 'gather_wood.wantWood': 1.0, 'follow_player.playerNear': 1.0, 'idle.bias': 0 },
    DEFAULT_WEIGHTS,
  )
  const tieWorld = { ...base, player: { dist: 0, name: 'Public_Polaris' } }
  const noHyst = chooseGoal(tieWorld, { weights: w, current: null })
  const withHyst = chooseGoal(tieWorld, { weights: w, current: 'follow_player', hysteresis: 0.15 })
  t('平局时按固定顺序取第一个', noHyst.goal === 'gather_wood', noHyst.goal)
  t('滞回让当前目标胜出', withHyst.goal === 'follow_player', withHyst.goal)
  t('当前目标赢了就不算切换', withHyst.switched === false)
}
{
  const r = chooseGoal(base, { current: 'gather_wood' })
  t('同一目标不算切换', r.switched === false)
}

/* ------------------------------------------------------- 纯函数性质 --- */

{
  const a = chooseGoal(base)
  const b = chooseGoal(JSON.parse(JSON.stringify(base)))
  t('同样输入两次结果一致', a.goal === b.goal && JSON.stringify(a.scores) === JSON.stringify(b.scores))
}
{
  const feats = goalFeatureVector(base)
  let inRange = true
  for (const g of GOALS) {
    for (const k of GOAL_FEATURES[g]) {
      const v = feats[g][k]
      if (!(v >= 0 && v <= 1)) {
        inRange = false
        console.log(`     越界: ${g}.${k} = ${v}`)
      }
    }
  }
  t('所有特征都在 [0,1]', inRange)
}
{
  const flat = flattenWeights(DEFAULT_WEIGHTS)
  const back = unflattenWeights(flat)
  t('权重摊平/还原往返一致', JSON.stringify(back) === JSON.stringify(DEFAULT_WEIGHTS))
}
{
  const u = utilityOf('gather_wood', goalFeatureVector(base), DEFAULT_WEIGHTS)
  t('空背包时 gather_wood 效用为正', u > 0, String(u))
}
{
  const { utilities } = goalUtilities(base)
  t('效用表覆盖全部目标', GOALS.every((g) => Number.isFinite(utilities[g])))
}

/* ---------------------------------------------------------- 鲁棒性 --- */

{
  t('null 输入不崩', typeof chooseGoal(null).goal === 'string')
  t('空对象不崩', typeof chooseGoal({}).goal === 'string')
  t('未知当前目标不影响', chooseGoal(base, { current: 'nonexistent' }).goal === 'gather_wood')
}

/* -------------------------------------------------------- 与旧规则对齐 --- */

{
  // 旧规则说"砍到 8 个木头才停"，但那个 8 是魔数：
  // 6 个木头已经够做工作台 + 木镐，此时转去挖石头是**更好的**行为。
  // 所以这里只硬性要求"缺木很多时必须先砍树"，不强求 8 这个精确阈值。
  const mustWood = [{ ...base }, { ...base, inv: { ...base.inv, logs: 2 } }]
  t(
    '木头明显不足时一律 gather_wood',
    mustWood.every((c) => chooseGoal(c).goal === 'gather_wood'),
  )
  const mid = chooseGoal({ ...base, inv: { ...base.inv, logs: 6 } }).goal
  // 木头接近够时，优先做工作台（然后再挖石头），两者都比死等 8 个木头好
  t('木头接近够时可以转合成/采集', ['craft_table', 'gather_stone', 'gather_wood'].includes(mid), mid)
}

console.log('─'.repeat(64))
console.log(`${pass} 通过 / ${fail} 失败`)
if (fail) process.exitCode = 1