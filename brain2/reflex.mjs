/**
 * reflex.mjs — L0 反射层
 *
 * 这一层的作用是**保命**，不是决策。它永远最高优先、永不学习、永不被目标层覆盖。
 *
 * 为什么单独抽出来：
 *   原来的 9 条规则混在一个优先级列表里，"hp≤6 就跑" 和 "木头不够就砍树" 是同级公民。
 *   分层之后语义清楚了：反射是**否决权**（veto），目标是**选择权**。危险时目标挂起，不是取消。
 *
 * 契约：
 *   checkReflex(features) → { veto: true, name, action } | { veto: false }
 *
 *   features 的形状与 `encodeFeatures`(mineflayer) / `encodeClientFeatures`(客户端) 一致，
 *   所以两套后端共用同一份反射逻辑。
 */

/** 反射动作类型（由执行层翻译成具体技能） */
export const REFLEX_ACTIONS = ['STOP', 'JUMP', 'MOVE_AWAY', 'FLEE', 'EAT']

/**
 * 反射规则表。顺序即优先级（越靠前越致命）。
 *
 * 每条：{ name, when(f) → bool, act(f) → {type, ...} }
 * ⚠️ 这里不要写"想做什么"，只写"必须立刻脱离什么"。
 */
export const REFLEXES = [
  {
    // 掉出世界：已经无解，唯一正确动作是停手并上报
    name: 'void_fall',
    when: (f) => Number(f.y) < -60,
    act: () => ({ type: 'STOP', reason: 'void_fall' }),
  },
  {
    // 溺水：脚下不是地面且在水里、Y 偏低
    name: 'drowning',
    when: (f) => Boolean(f.inWater) && Number(f.y) < 62,
    act: () => ({ type: 'JUMP', reason: 'drowning' }),
  },
  {
    // 脚下是岩浆：先离开，什么都别管
    name: 'lava_below',
    when: (f) => /lava/.test(String(f.below || '')),
    act: () => ({ type: 'MOVE_AWAY', dist: 8, reason: 'lava_below' }),
  },
  {
    // 濒死且有怪贴脸
    name: 'critical_hp',
    when: (f) => Number(f.hp) <= 6 && f.hostile && Number(f.hostile.dist) < 10,
    act: (f) => ({ type: 'FLEE', from: f.hostile, reason: 'critical_hp' }),
  },
  {
    // 饿到影响回血了，且身上有食物 → 立刻吃。
    // 这属于**生理反射**（跟饿到濒死同类），不该跟"砍树"比效用分数。
    name: 'hungry',
    when: (f) => Number(f.food) <= 10 && Number((f.inv && f.inv.food) || 0) > 0,
    act: () => ({ type: 'EAT', reason: 'hungry' }),
  },
]

/**
 * 检查是否需要反射介入。
 * @param {object} f 特征（encodeFeatures 形状）
 * @param {Array} list 规则表（测试时可注入）
 * @returns {{veto:false} | {veto:true, name:string, action:object}}
 */
export function checkReflex(f, list = REFLEXES) {
  if (!f || typeof f !== 'object') return { veto: false }
  for (const r of list) {
    let hit = false
    try {
      hit = Boolean(r.when(f))
    } catch {
      hit = false // 单条反射异常不能影响其它反射
    }
    if (!hit) continue
    let action
    try {
      action = typeof r.act === 'function' ? r.act(f) : r.act
    } catch {
      action = { type: 'STOP', reason: r.name }
    }
    return { veto: true, name: r.name, action }
  }
  return { veto: false }
}
