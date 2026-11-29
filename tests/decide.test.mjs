#!/usr/bin/env node
/**
 * decide.test.mjs — 分层决策器单测
 *
 * 验的是「组合正确性」：反射优先于目标、目标到动作的映射、输出形状兼容旧 decide。
 *
 * 用法：node tests/decide.test.mjs
 */

import { decideLayered } from '../brain2/decide.mjs'
import { DEFAULT_WEIGHTS } from '../brain2/goals.mjs'

let pass = 0
let fail = 0
const t = (name, ok, extra = '') => {
  if (ok) pass += 1
  else fail += 1
  console.log(`  ${ok ? 'OK  ' : 'FAIL'} ${name}${extra ? '  ' + extra : ''}`)
}

console.log('分层决策器单测')
console.log('─'.repeat(64))

const base = {
  hp: 20, food: 20, y: 70, onGround: true, inWater: false, isNight: false, light: 15,
  below: 'grass_block', above: 'air',
  inv: { logs: 0, cobble: 0, furnace: 1, food: 0 },
  hostile: { kind: null, dist: 999, dx: 0, dz: 0 },
  player: { dist: 999, dx: 0, dz: 0, name: null },
}

/* ----------------------------------------------------- 反射优先于目标 --- */

{
  const d = decideLayered({ ...base, hp: 4, hostile: { kind: 'zombie', dist: 5, dx: 1, dz: 0 } })
  t('低血+怪：反射接管', d.kind === 'act' && d.rule === 'critical_hp', d.rule)
  t('反射动作是 FLEE', d.action && d.action.type === 'FLEE')
  t('带 reflex 标记', d.reflex === 'critical_hp')
}
{
  const d = decideLayered({ ...base, inWater: true, y: 40 })
  t('溺水：反射接管', d.kind === 'act' && d.rule === 'drowning', d.rule)
  t('溺水动作是 SURFACE', d.action && d.action.type === 'SURFACE')
}
{
  const d = decideLayered({ ...base, below: 'lava' })
  t('脚下岩浆：反射接管', d.kind === 'act' && d.rule === 'lava_below', d.rule)
  t('岩浆动作是 MOVE_AWAY', d.action && d.action.type === 'MOVE_AWAY')
}
{
  // 反射优先：即使目标是 gather_wood，低血也先逃
  const d = decideLayered({ ...base, hp: 3, hostile: { kind: 'creeper', dist: 4, dx: 1, dz: 0 } })
  t('反射不被目标抢走', d.rule === 'critical_hp', d.rule)
}

/* ---------------------------------------------------- 目标到动作映射 --- */

{
  const d = decideLayered(base)
  t('空背包 → gather_wood', d.kind === 'act' && d.rule === 'goal:gather_wood', d.rule)
  t('动作是 GATHER log', d.action.type === 'GATHER' && d.action.kind === 'log')
  // 每次只挖 1-2 个就重新决策（响应性优先，不再一口气挖 8 个）
  t('count 小而短（每次 1-2 个）', d.action.count >= 1 && d.action.count <= 2, String(d.action.count))
  t('带 goal 字段', d.goal === 'gather_wood')
}
{
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 8, table: 1, pickaxe: 1 } })
  t('木头够 → gather_stone', d.rule === 'goal:gather_stone', d.rule)
  t('动作是 GATHER stone', d.action.type === 'GATHER' && d.action.kind === 'stone')
}
{
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 8, cobble: 16, furnace: 1, food: 3, table: 1, pickaxe: 1 } })
  t('都够 → 不空转（现在会四处走走）', (d.kind === 'idle') || (d.kind === 'act' && d.action && d.action.type === 'WANDER'), d.kind + '/' + (d.action && d.action.type))
}

/* ---------------------------------------------------------- 交棒场景 --- */

{
  // 夜间庇护：没人可跟时原地待着（乱跑进怪堆更危险）
  const d = decideLayered({ ...base, isNight: true, light: -1 })
  t('夜间没人可跟 → 待在附近不跑远', d.kind === 'idle', d.kind)
}
{
  // 夜间有人在附近 → 去他那儿
  const d = decideLayered({
    ...base, isNight: true, light: -1,
    player: { dist: 6, name: 'Public_Polaris' },
  })
  t('夜间有队友 → 跟过去', d.kind === 'act' && d.rule === 'goal:shelter', d.rule)
  t('动作是 FOLLOW_PLAYER', d.action && d.action.type === 'FOLLOW_PLAYER')
}

/* ---------------------------------------------------------- 合成目标 --- */

{
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 6 } })
  t('有木头没工作台 → craft_table', d.rule === 'goal:craft_table', d.rule)
  t('动作是 CRAFT', d.action && d.action.type === 'CRAFT' && d.action.item === 'crafting_table')
}
{
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 6, table: 1 } })
  t('有工作台 → 不再选 craft_table', d.rule !== 'goal:craft_table', d.rule)
}
{
  // 有工作台、有木料、没镐 → 先做木镐（空手挖石头要 7.5 秒）
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 6, table: 1 } })
  t('有台有木没镐 → craft_tools', d.rule === 'goal:craft_tools', d.rule)
  t('动作是 CRAFT wooden_pickaxe', d.action && d.action.type === 'CRAFT' && d.action.item === 'wooden_pickaxe')
}
{
  // 没镐就不该去挖石头
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 8, cobble: 0, furnace: 1, table: 1 } })
  t('没镐不挖石头', d.rule !== 'goal:gather_stone', d.rule)
}
{
  const d = decideLayered({ ...base, inv: { ...base.inv, logs: 1 } })
  t('木头太少时先砍树而不是做台子', d.rule === 'goal:gather_wood', d.rule)
}

/* -------------------------------------------------------- 输出形状 --- */

{
  const d = decideLayered(base)
  const hasKind = ['act', 'escalate', 'idle'].includes(d.kind)
  t('kind 取值合法', hasKind, d.kind)
  t('act 必带 action', d.kind !== 'act' || (d.action && typeof d.action.type === 'string'))
  t('带 rule 便于日志', typeof d.rule === 'string')
}

/* ------------------------------------------------------------ 滞回 --- */

{
  // 连续两次同局面：第二次传 currentGoal，应该不切换
  const first = decideLayered(base)
  const second = decideLayered(base, { currentGoal: first.goal })
  t('目标稳定不抖动', second.goal === first.goal, second.goal)
  t('switched 为 false', second.switched === false)
}

/* ---------------------------------------------------------- 鲁棒性 --- */

{
  t('null 输入不崩', typeof decideLayered(null).kind === 'string')
  t('空对象不崩', typeof decideLayered({}).kind === 'string')
  // 权重缺字段时不能崩
  const d = decideLayered(base, { weights: {} })
  t('空权重不崩', typeof d.kind === 'string', d.kind)
}

/* ------------------------------------------------ 与旧引擎的等价性抽样 --- */

{
  // 三个旧规则的关键场景，新引擎应给出同类结果
  const cases = [
    { name: '安全+缺木', f: base, wantKind: 'act', wantRule: 'goal:gather_wood' },
    { name: '低血逃命', f: { ...base, hp: 5, hostile: { kind: 'zombie', dist: 8, dx: 1, dz: 0 } }, wantKind: 'act', wantRule: 'critical_hp' },
    { name: '溺水', f: { ...base, inWater: true, y: 40 }, wantKind: 'act', wantRule: 'drowning' },
  ]
  for (const c of cases) {
    const d = decideLayered(c.f)
    t(`等价性：${c.name}`, d.kind === c.wantKind && d.rule === c.wantRule, `${d.kind}/${d.rule}`)
  }
}

/* ------------------------------------------------------- 实机回归 --- */

{
  // 2026-11-29 实机样本：机器人血 18.77、饥饿 13、骷髅在 10.3 格，
  // 旧的特征算法把"饥饿 13"当成掉了一半、"10 格外"当成威胁，误判成 survive → ESCALATE。
  // 健康状态下附近有只骷髅，应该继续干活（顺带躲远点），不该求援。
  const live = {
    ...base,
    hp: 18.77,
    food: 13,
    below: 'stone',
    hostile: { kind: 'skeleton', dist: 10.34, dx: -9.78, dz: 3.26 },
  }
  const d = decideLayered(live)
  t('实机回归：健康+远处骷髅 → 继续干活', d.rule === 'goal:gather_wood', `${d.kind}/${d.rule}`)
}
{
  // 真饿了且没食物 → 才该求援
  const d = decideLayered({ ...base, food: 5 })
  t('真饿了没食物 → escalate', d.kind === 'escalate' && d.reason === 'no_food', `${d.kind}/${d.reason}`)
}
{
  // 饿了但有食物 → 自己吃，不要求援
  const d = decideLayered({ ...base, food: 8, inv: { ...base.inv, food: 2 } })
  t('饿但有食物 → 自己吃', d.kind === 'act' && d.action.type === 'EAT', `${d.kind}/${d.action && d.action.type}`)
}
{
  // 贴脸的怪且血够 → 打，不逃不求助
  const d = decideLayered({ ...base, hp: 18, hostile: { kind: 'zombie', dist: 4, dx: 1, dz: 0 } })
  t('贴脸怪+血够 → 打', d.kind === 'act' && d.action.type === 'ATTACK', `${d.kind}/${d.action && d.action.type}`)
}

console.log('─'.repeat(64))
console.log(`${pass} 通过 / ${fail} 失败`)
if (fail) process.exitCode = 1
/* ------------------------------ L1 补全：挖铁矿 / 饿了去打猎 ------------------------------ */

{
  const base = { hp: 20, food: 20, y: 70, isNight: false, light: 15,
    hostile: { dist: 999 }, player: { dist: 999 }, onGround: true, inWater: false }
  const inv = (over = {}) => ({ logs: 8, cobble: 20, planks: 2, sticks: 2, table: 1,
    pickaxe: 1, woodenPickaxe: 1, stonePickaxe: 1, food: 0, furnace: 1,
    coal: 0, charcoal: 8, ironIngot: 0, ironOre: 0, toolWorstPercent: 90, ...over })

  // 基础资源够、没铁锭 -> 去挖铁矿（铁器时代入口）
  {
    const d = decideLayered({ ...base, inv: inv() })
    t('基础够没铁锭 -> mine_iron', d.rule === 'goal:mine_iron', d.rule)
    t('挖铁矿动作是 iron_ore', d.action && d.action.kind === 'iron_ore', JSON.stringify(d.action))
  }
  // 铁锭够了就别再挖
  {
    const d = decideLayered({ ...base, inv: inv({ ironIngot: 3 }) })
    t('铁锭够了 -> 不再 mine_iron', d.rule !== 'goal:mine_iron', d.rule)
  }
  // 没石镐不该去挖铁（木镐挖不动）
  {
    const d = decideLayered({ ...base, inv: inv({ stonePickaxe: 0 }) })
    t('没石镐 -> 不 mine_iron', d.rule !== 'goal:mine_iron', d.rule)
  }
  // 饿了但没吃的 -> 不再空转 EAT，而是去打猎
  {
    const d = decideLayered({ ...base, food: 6, inv: inv({ food: 0 }) })
    t('饿了没吃的 -> HUNT（不是 EAT）', !(d.action && d.action.type === 'EAT'), JSON.stringify(d.action))
  }
}