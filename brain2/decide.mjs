/**
 * decide.mjs — 分层决策器（组合 L0 反射 + L1 目标）
 *
 * 这是 brain.mjs 里 `decide()` 的新实现。旧的「9 条优先级规则」保留为 `rules` 引擎，
 * 通过 `ctx.engine` 切换，便于 A/B 对比和回退。
 *
 * 流程：
 *   1. 反射层有否决权 → 立刻执行反射动作，目标挂起（不是取消）
 *   2. 否则选目标 → 把目标翻译成动作（规划器落地前，先用直接映射）
 *
 * 输出契约与旧 decide() 兼容：{ kind, action, reason, rule }，外加 goal / scores。
 */

import { checkReflex } from './reflex.mjs'
import { chooseGoal, DEFAULT_WEIGHTS } from './goals.mjs'

/** 反射动作类型 → 执行层动作类型 */
const REFLEX_TO_ACTION = {
  STOP: { type: 'IDLE' }, // 停手就是不再动，不需要额外动作
  JUMP: { type: 'SURFACE' },
  MOVE_AWAY: { type: 'MOVE_AWAY', dist: 8 },
  FLEE: { type: 'FLEE' },
  EAT: { type: 'EAT' },
}

/**
 * 目标 → 动作。
 *
 * ⚠️ 这是**规划器落地前的过渡映射**：每个目标直接对应一个动作。
 * P4 的 planner 接上之后，这里换成「目标 → 计划 → 下一步」。
 */
function goalToAction(goal, f) {
  switch (goal) {
    case 'gather_wood': {
      const have = Number((f.inv && f.inv.logs) || 0)
      // 每次只挖 1-2 个就重新决策。一个 2 分钟不抬头的动作既不像真人，
      // 也会错过中途的变化（遇到怪、发现矿、工具断了）。
      return { type: 'GATHER', kind: 'log', count: Math.min(2, Math.max(1, 8 - have)) }
    }
    case 'gather_stone': {
      const have = Number((f.inv && f.inv.cobble) || 0)
      return { type: 'GATHER', kind: 'stone', count: Math.min(2, Math.max(1, 16 - have)) }
    }
    case 'mine_iron': {
      // GATHER kind 直接给方块名 —— 插件那边已经支持任意方块（以前只认 log/stone）
      return { type: 'GATHER', kind: 'iron_ore', count: 3 }
    }
    case 'craft_table':
      return { type: 'CRAFT', item: 'crafting_table', count: 1 }
    case 'craft_tools':
      // 已有木镐 + 够圆石 → 升级石镐；否则先做木镐。
      // （以前硬编码 wooden_pickaxe，所以她做出木镐后就永远卡在这一步）
      if (f && f.inv && Number(f.inv.woodenPickaxe) > 0 && Number(f.inv.stonePickaxe) < 1 && Number(f.inv.cobble) >= 3) {
        return { type: 'CRAFT', item: 'stone_pickaxe', count: 1 }
      }
      return { type: 'CRAFT', item: 'wooden_pickaxe', count: 1 }
    case 'get_food': {
      // 🔴 以前无条件返回 EAT —— 结果"饿了但没吃的"时候她会反复调 EAT 空转，
      //    而 HUNT（打动物拿肉）这个动作写好了却**从来没有目标调用它**，等于死功能。
      //    现在按背包里有没有吃的分流：有就吃，没有就去打猎。
      const food = Number((f && f.inv && f.inv.food) || 0)
      if (food > 0) return { type: 'EAT' }
      return { type: 'HUNT' }
    }
    case 'follow_player':
      return { type: 'FOLLOW_PLAYER' }
    case 'survive': {
      // 反射层没接过（说明不是濒死），所以这里是"还能处理"的生存问题。
      // 分情况，不要一律求援 —— 求援一次就是一次 LLM 调用。
      const hp = Number(f.hp ?? 20)
      const food = Number(f.food ?? 20)
      const hasFood = Number((f.inv && f.inv.food) || 0) > 0
      const hd = Number((f.hostile && f.hostile.dist) ?? 999)

      if (hd < 6 && hp > 12) return { type: 'ATTACK' } // 血还够，清掉贴脸的
      if (food <= 10 && hasFood) return { type: 'EAT' } // 饿但有吃的
      if (food <= 10) return { type: 'ESCALATE', reason: 'no_food' } // 真没吃的，要问
      return { type: 'ATTACK' } // 剩下的就是有威胁，打
    }
    case 'shelter': {
      // 夜间庇护，按优先级：
      //   1) 离家太远 → 先回家（用户点名：不要大晚上离家太远）
      //   2) 玩家在附近 → 去他那儿（最实用的避难所就是队友）
      //   3) 都不满足 → 原地待着，别乱跑进怪堆
      const b = f.base || f.home
      if (b && Number(b.dist) > 24) return { type: 'GOTO', x: b.x, z: b.z, reason: 'go_base' }
      const pd = Number((f.player && f.player.dist) ?? 999)
      if (pd < 24 && f.player && f.player.name) return { type: 'FOLLOW_PLAYER' }
      return { type: 'IDLE' }
    }
    case 'smelt': {
      return { type: 'SMELT' }
    }
    case 'craft_furnace': {
      // 石头囤够了，把它变成一个有用的东西
      return { type: 'CRAFT', item: 'furnace', count: 1 }
    }
    case 'dig_deeper': {
      // 闲得发慌了 —— 挖点石头，就当是在探索地下
      return { type: 'GATHER', kind: 'stone', count: 2 }
    }
    case 'return_home': {
      // 回基地：把基地坐标当 goto 目标
      const b = f && f.base
      if (b && Number.isFinite(b.x) && Number.isFinite(b.z)) {
        return { type: 'GOTO', x: b.x, z: b.z, reason: 'go_home' }
      }
      return { type: 'WANDER' }
    }
    case 'idle':
    default:
      // 🔴 闲着的时候**不要站着发呆**。
      //    以前 idle 返回 IDLE，人就杵在原地不动 —— 看着像卡死/发呆。
      //    现在改成"随便走走"：她不知道干嘛时就四处看看，顺便可能发现新资源。
      //    这不是乱走：WANDER 会挑一个没去过的大致方向走 15-25 格。
      return { type: 'WANDER' }
  }
}

/**
 * 分层决策。
 *
 * @param {object} f 世界特征（encodeFeatures / encodeClientFeatures 形状）
 * @param {object} [o]
 * @param {object} [o.weights]    目标权重
 * @param {string} [o.currentGoal] 当前目标（滞回用）
 * @param {number} [o.hysteresis]
 * @returns {{kind:'act'|'escalate'|'idle', action?:object, reason?:string, rule?:string,
 *            goal?:string, scores?:object, reflex?:string, switched?:boolean}}
 */
export function decideLayered(f, { weights = DEFAULT_WEIGHTS, currentGoal = null, hysteresis = 0.15, blocked = null } = {}) {
  // 1) 反射层：保命优先，永远最高
  const reflex = checkReflex(f)
  if (reflex.veto) {
    const mapped = REFLEX_TO_ACTION[reflex.action.type] || { type: 'IDLE' }
    const action = { ...mapped, ...reflex.action, type: mapped.type }
    if (action.type === 'IDLE') {
      return { kind: 'idle', rule: reflex.name, goal: currentGoal || 'survive', reflex: reflex.name }
    }
    return {
      kind: 'act',
      rule: reflex.name,
      goal: currentGoal || 'survive',
      reflex: reflex.name,
      action,
    }
  }

  // 2) 目标层：效用最大者（blocked 里的目标会被临时屏蔽）
  const picked = chooseGoal(f, { weights, current: currentGoal, hysteresis, blocked })
  const action = goalToAction(picked.goal, f || {})

  if (action.type === 'IDLE') {
    return { kind: 'idle', rule: 'goal:' + picked.goal, goal: picked.goal, scores: picked.scores, switched: picked.switched }
  }
  if (action.type === 'ESCALATE') {
    return {
      kind: 'escalate',
      reason: action.reason,
      rule: 'goal:' + picked.goal,
      goal: picked.goal,
      scores: picked.scores,
      switched: picked.switched,
    }
  }
  return {
    kind: 'act',
    rule: 'goal:' + picked.goal,
    goal: picked.goal,
    scores: picked.scores,
    switched: picked.switched,
    action,
  }
}
