#!/usr/bin/env node
/**
 * reflex.test.mjs — L0 反射层单测
 *
 * 反射层是保命的，错了会掉命，所以每条反射都要有正反例，还要验优先级和异常隔离。
 *
 * 用法：node tests/reflex.test.mjs
 */

import { checkReflex, REFLEXES } from '../brain2/reflex.mjs'

let pass = 0
let fail = 0
const t = (name, ok, extra = '') => {
  if (ok) pass += 1
  else fail += 1
  console.log(`  ${ok ? 'OK  ' : 'FAIL'} ${name}${extra ? '  ' + extra : ''}`)
}

/** 安全基线：一个什么都不触发的局面 */
const base = {
  hp: 20, food: 20, y: 70, onGround: true, inWater: false,
  below: 'grass_block', above: 'air',
  inv: { logs: 0, food: 0, cobble: 0 },
  hostile: { kind: null, dist: 999, dx: 0, dz: 0 },
}

console.log('反射层单测')
console.log('─'.repeat(60))

/* ---------------------------------------------------------- 安全基线 --- */

{
  const r = checkReflex(base)
  t('安全局面不介入', r.veto === false, JSON.stringify(r))
}

/* ---------------------------------------------------------- void_fall --- */

{
  const r = checkReflex({ ...base, y: -70 })
  t('Y=-70 触发 void_fall', r.veto === true && r.name === 'void_fall', r.name)
  t('void_fall 动作是 STOP', r.action && r.action.type === 'STOP')
}
{
  const r = checkReflex({ ...base, y: -50 })
  t('Y=-50 不触发', r.veto === false)
}

/* ----------------------------------------------------------- drowning --- */

{
  const r = checkReflex({ ...base, inWater: true, y: 40 })
  t('水下 Y=40 触发 drowning', r.veto === true && r.name === 'drowning', r.name)
  t('drowning 动作是 JUMP', r.action && r.action.type === 'JUMP')
}
{
  const r = checkReflex({ ...base, inWater: true, y: 70 })
  t('水面 Y=70 不触发', r.veto === false)
}

/* -------------------------------------------------------- lava_below --- */

{
  const r = checkReflex({ ...base, below: 'lava' })
  t('脚下岩浆触发 lava_below', r.veto === true && r.name === 'lava_below', r.name)
  t('lava_below 动作是 MOVE_AWAY', r.action && r.action.type === 'MOVE_AWAY' && r.action.dist > 0)
}
{
  const r = checkReflex({ ...base, below: 'stone' })
  t('脚下石头不触发', r.veto === false)
}

/* -------------------------------------------------------- critical_hp --- */

{
  const f = { ...base, hp: 5, hostile: { kind: 'zombie', dist: 8, dx: 2, dz: 1 } }
  const r = checkReflex(f)
  t('低血+贴脸怪触发 critical_hp', r.veto === true && r.name === 'critical_hp', r.name)
  t('FLEE 带着 from 目标', r.action && r.action.type === 'FLEE' && r.action.from && r.action.from.kind === 'zombie')
}
{
  const r = checkReflex({ ...base, hp: 5 })
  t('低血但没怪不触发', r.veto === false)
}

/* ---------------------------------------------------------- starvation --- */

{
  const r = checkReflex({ ...base, food: 5, inv: { ...base.inv, food: 3 } })
  t('饿了且有食物触发 hungry', r.veto === true && r.name === 'hungry', r.name)
  t('hungry 动作是 EAT', r.action && r.action.type === 'EAT')
}
{
  const r = checkReflex({ ...base, food: 5, inv: { ...base.inv, food: 0 } })
  t('饿了但没食物不触发', r.veto === false)
}

/* -------------------------------------------------------------- 优先级 --- */

{
  // 同时满足 drowning 和 critical_hp：drowning 更靠前，应该赢
  const f = { ...base, inWater: true, y: 40, hp: 4, hostile: { kind: 'drowned', dist: 3, dx: 1, dz: 0 } }
  const r = checkReflex(f)
  t('同时满足时取更致命的那条', r.name === 'drowning', r.name)
}

/* ------------------------------------------------------------ 异常隔离 --- */

{
  const boom = { name: 'boom', when: () => { throw new Error('x') }, act: { type: 'STOP' } }
  const r = checkReflex(base, [boom, ...REFLEXES])
  t('单条反射抛错被跳过', r.veto === false)
}
{
  // act 抛错时退化成 STOP，不能炸掉整个循环
  const bad = { name: 'bad', when: () => true, act: () => { throw new Error('y') } }
  const r = checkReflex(base, [bad])
  t('act 抛错退化为 STOP', r.veto === true && r.action.type === 'STOP')
}

/* -------------------------------------------------------------- 边界 --- */

{
  t('null 输入不崩', checkReflex(null).veto === false)
  t('空对象不崩', checkReflex({}).veto === false)
}

console.log('─'.repeat(60))
console.log(`${pass} 通过 / ${fail} 失败`)
if (fail) process.exitCode = 1
