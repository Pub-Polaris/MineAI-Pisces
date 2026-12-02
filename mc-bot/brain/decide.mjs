/**
 * L1 决策（Java `Decide` 的子集）：反射 → 跟随维护 → 风险门 → 效用目标。
 *
 * 纯函数，不执行动作；执行在 executor.mjs。
 */
import { chooseGoal, phaseOf } from './goals.mjs'
import { checkReflex } from './reflex.mjs'

export const RISKY_GOALS = new Set(['gather_wood'])
export const MIN_COMMIT_MS = 4000

export function riskGate(f, goal, home = null) {
  if (!RISKY_GOALS.has(goal)) return null
  const night = Boolean(f.isNight)
  const weak = f.hp < 8
  const hungry = f.food < 8
  if (!night && !weak && !hungry) return null
  if ((weak || hungry) && f.foodItems > 0) return { type: 'eat', rule: 'risk_eat' }
  const baseDist = home ? Math.hypot(f.y * 0 + (f.baseX ?? 0) - home.x, (f.baseZ ?? 0) - home.z) : f.baseDist
  if (baseDist > 8) return { type: 'goto_home', rule: 'risk_home' }
  return { type: 'wait', rule: 'risk_idle' }
}

/**
 * @param {object} f Feature
 * @param {object} ctx { currentGoal, goalSince, now, minCommitMs, phase, idleSecs, home, followEnabled }
 */
export function decide(f, ctx = {}) {
  const reflex = checkReflex(f)
  if (reflex) {
    return { kind: 'reflex', rule: reflex.name, action: reflex.action, goal: 'survive', basis: 'rule' }
  }

  // 跟随维护：玩家 24 格内、她状态好、附近没怪、距离 >4 时优先跟着人
  if (ctx.followEnabled !== false && f.playerDist <= 24 && f.hp >= 12
      && f.hostileDist > 12 && f.playerDist > 4 && f.playerName) {
    return {
      kind: 'maintenance', rule: 'follow_player', goal: 'follow_player',
      action: { type: 'follow', name: f.playerName, distance: 3 }, basis: 'rule',
    }
  }

  const now = ctx.now ?? Date.now()
  const phase = ctx.phase ?? phaseOf(ctx.dayTime)
  const committed = ctx.currentGoal && ctx.minCommitMs !== 0
    && now - (ctx.goalSince ?? 0) < (ctx.minCommitMs ?? MIN_COMMIT_MS)
  const goal = committed
    ? ctx.currentGoal
    : chooseGoal(f, {
      current: ctx.currentGoal,
      hysteresis: 0.15,
      blocked: ctx.blocked || null,
      phase,
    }).goal

  const gate = riskGate(f, goal, ctx.home || null)
  if (gate) {
    return {
      kind: 'goal', rule: gate.rule, goal, action: gate, basis: 'rule',
      scores: chooseGoal(f, { current: ctx.currentGoal, phase }).scores,
    }
  }
  return { kind: 'goal', rule: 'goal:' + goal, goal, basis: 'rule' }
}
