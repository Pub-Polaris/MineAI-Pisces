import { planWith } from './plan.mjs'

/**
 * goals.mjs — L1 目标选择层（效用评分，权重可学）
 *
 * 取代原来的「9 条优先级规则」。
 *
 * 为什么用效用而不是优先级：
 *   · 优先级是魔数，说不出「为什么这个比那个更值得做」；
 *   · 效用能表达"多做一点 A 就少做一点 B"的权衡；
 *   · 最关键：效用是 **Σ w·x 的线性形式**，权重能用几十条样本学出来。
 *
 * 🔴 关键设计：**前置条件要乘进需求里，不能独立加分**。
 *   反例（现在修掉的）：石头已经够了（stoneDeficit=0），但 `haveWood` 和 `safeToAct`
 *   作为独立特征仍然各贡献分数，导致「资源都够了还在选挖石头」。
 *   正解：`wantStone = stoneDeficit × haveWood × safeToAct` —— 需求为 0 时整项为 0。
 *   这样既保持线性可学（权重还是简单系数），又不会在无事可做时乱选。
 *
 * 契约：
 *   chooseGoal(features, { weights, current, hysteresis }) → { goal, scores, features, switched }
 *
 * 特征形状与 reflex.mjs / encodeFeatures 一致，两套后端共用。
 */

/* ------------------------------------------------------------- 目标定义 --- */

export const GOALS = [
  'survive',
  'gather_wood',
  'craft_table',
  'craft_tools',
  'gather_stone',
  'mine_iron',
  'get_food',
  'shelter',
  'follow_player',
  'smelt',
  'craft_furnace',
  'dig_deeper',
  'return_home',
  'idle',
]

/**
 * 每个目标用哪些特征（**顺序固定**，权重向量按这个顺序存）。
 * 所有特征取值都归一化到 [0,1]，且**已经内含前置条件**。
 */
export const GOAL_FEATURES = {
  survive: ['hpDeficit', 'foodDeficit', 'hostileNear'],
  gather_wood: ['wantWood'],
  craft_table: ['wantTable'],
  craft_tools: ['wantTools'],
  gather_stone: ['wantStone'],
  // 铁器时代入口：有石镐、没铁锭、还没挖到过铁 -> 想去挖铁矿
  mine_iron: ['wantIron'],
  get_food: ['wantFood'],
  shelter: ['wantShelter'],
  follow_player: ['playerNear'],
  smelt: ['wantSmelt'],
  craft_furnace: ['wantFurnace'],
  dig_deeper: ['wantDig'],
  return_home: ['wantHome'],
  idle: ['bias'],
}

/** 初始权重（从旧 9 条规则的优先级反推，之后由数据学习覆盖） */
export const DEFAULT_WEIGHTS = {
  survive: { hpDeficit: 3.0, foodDeficit: 2.5, hostileNear: 2.5 },
  gather_wood: { wantWood: 1.8 },
  craft_table: { wantTable: 1.2 },
  craft_tools: { wantTools: 1.6 },
  gather_stone: { wantStone: 1.0 },
  mine_iron: { wantIron: 1.15 },
  get_food: { wantFood: 1.4 },
  shelter: { wantShelter: 2.1 },
  follow_player: { playerNear: 0.5 },
  // 想挖点东西 —— 不依赖缺口的长期愿望，闲久了就会想做点什么
  // 石头囤多了就想把它用起来（熔炉是石头的第一个正经用途）
  // 有炉子、有可烧的、有燃料 -> 想烧点东西
  smelt: { wantSmelt: 1.3 },
  craft_furnace: { wantFurnace: 1.0 },
  dig_deeper: { wantDig: 1.1 },
  return_home: { wantHome: 2.4 },  // 高于 gather_wood(1.8)，低于 survive(3.0)
  idle: { bias: 0.05 },
}

const clamp01 = (x) => (Number.isFinite(x) ? Math.max(0, Math.min(1, x)) : 0)
const num = (x, d) => (Number.isFinite(Number(x)) ? Number(x) : d)

/* --------------------------------------------------------- 特征计算 --- */

/**
 * 把世界特征映射成每个目标的 [0,1] 特征向量。
 * 纯函数：同样的输入必得同样的输出（可复现、可缓存）。
 */
export function goalFeatureVector(f) {
  const w = f && typeof f === 'object' ? f : {}

  const hp = num(w.hp, 20)
  const food = num(w.food, 20)
  const logs = num(w.inv && w.inv.logs, 0)
  const cobble = num(w.inv && w.inv.cobble, 0)
  const foodItems = num(w.inv && w.inv.food, 0)
  const hostileDist = num(w.hostile && w.hostile.dist, 999)
  const playerDist = num(w.player && w.player.dist, 999)
  const isNight = w.isNight === true
  const light = num(w.light, -1)

  // 能不能安心干活：没怪在近处、血不至于太低
  const safeToAct = hostileDist > 12 && hp > 10 ? 1 : hostileDist > 6 && hp > 14 ? 0.5 : 0

  // 需求（deficit）
  const logDeficit = clamp01((8 - logs) / 8)
  const stoneDeficit = clamp01((16 - cobble) / 16)
  const foodItemDeficit = clamp01((3 - foodItems) / 3)
  const hungry = clamp01((14 - food) / 14)


  // 客户端拿不到光照（light<0）时：天黑就按"确实黑"算，否则不算黑
  const dark = light < 0 ? (isNight ? 1 : 0) : clamp01((7 - light) / 7)

  // 前置条件
  const haveWood = clamp01(logs / 4) // 先有木头才谈得上挖石头
  const hasTable = Number((w.inv && w.inv.table) || 0) > 0
  const hasFurnace = Number((w.inv && w.inv.furnace) || 0) > 0
const hasPickaxe = Number((w.inv && w.inv.pickaxe) || 0) > 0
  const hasWoodPickaxe = Number((w.inv && w.inv.woodenPickaxe) || 0) > 0
const hasStonePickaxe = Number((w.inv && w.inv.stonePickaxe) || 0) > 0
  // 工具快坏了（<30%）→ 提前做备份，别等断了才发现什么都做不了
  const toolLow = Number((w.inv && w.inv.toolWorstPercent) || -1)
  const needBackupTool = toolLow >= 0 && toolLow < 30 ? 1 : 0
  const planks = Number((w.inv && w.inv.planks) || 0)
  const sticks = Number((w.inv && w.inv.sticks) || 0)

  // 🔴 L2 规划：算清楚"以现在的背包，到底能不能做出目标工具"。
  //    以前用 `planks + logs*4 >= 1` 这种粗判据 —— 只要有 1 块木头就认为能做，
  //    于是出现"想做木镐 → ensure 一路递归失败 → 报材料不足"的空转。
  //    现在交给规划器：它会把已有的木板/木棍也算进去，只报真的缺什么。
  const planBag = { oak_log: logs, planks, stick: sticks, cobblestone: cobble }
// 做哪种工具？
  //   没镐           -> 木镐
  //   工具快坏了     -> 木镐（备份要便宜、立刻能补上；这时候升级石镐反而拖）
  //   有木镐没石镐   -> 石镐（升级）
  const toolTarget =
    !hasPickaxe || needBackupTool > 0
      ? 'wooden_pickaxe'
      : hasWoodPickaxe && !hasStonePickaxe
        ? 'stone_pickaxe'
        : 'wooden_pickaxe'
  const toolPlan = planWith(toolTarget, 1, planBag)
  /**
   * 🔴 L2 -> L1：让**计划**驱动目标。
   *
   * 以前两层是断开的：规划器算得出「做石镐还缺 3 个圆石」，
   * 但目标层完全不知道这件事，只会按固定的库存缺口（cobble < 16）决定要不要挖 ——
   * 结果她库存看着够、计划却做不成，两边都不动。
   *
   * 现在把计划的缺口直接顶进对应采集目标的欲望里：计划说缺什么，她就更想去找什么。
   * （必须放在 toolPlan 之后 —— 依赖它的 missing 字段。）
   */
  const planMissing = (toolPlan && toolPlan.missing) || {}
  const planNeedWood = Number(planMissing.oak_log || 0) > 0 ? 1 : 0
  const planNeedCobble = Number(planMissing.cobblestone || 0) > 0 ? 1 : 0
  const planNeedIron = Number(planMissing.iron_ore || 0) > 0 ? 1 : 0
  // 差 1 个材料还是值得做（她常常只差一块木头）；差更多就该先去采集
  const toolWorth =
    toolPlan.feasible || Object.values(toolPlan.missing || {}).reduce((s, x) => s + x, 0) <= 1 ? 1 : 0

  // 回家：离基地太远（>40 格），或者在地下深处且手上没工具（弹尽粮绝）
  const baseDist = num(w.base && w.base.dist, 0)
  const deepUnderground = Number(w.y || 0) > 0 && Number(w.y) < 55
  const wantHome =
    baseDist > 40 || (deepUnderground && !hasPickaxe) ? 1 : 0

  return {
    survive: {
      // 🔴 阈值式而不是线性衰减：饥饿 13 是健康值，不该被当成"掉了一半"。
      //    hp 低于 12 才开始算，低于 3 到顶；food 同理。
      hpDeficit: clamp01((12 - hp) / 9),
      foodDeficit: clamp01((12 - food) / 8),
      // 只有 8 格内才算"有威胁"，10 格外的骷髅不该让我放弃干活
      hostileNear: hostileDist < 8 ? clamp01(1 - hostileDist / 8) : 0,
    },
    // 需求 × 前置条件 —— 需求为 0 时整项归零
    // 🔴 会不会「从失败里退让」：连续砍不到木头就该换个目标，不能一直撞。
    //    实测：附近树都够不着，她连着 6 次选 gather_wood，人杵着不动 60 秒。
    gather_wood: {
      wantWood: clamp01(logDeficit * safeToAct * clamp01(1 - num(w.failed && w.failed.gather_wood, 0) / 4)),
    },
    // 有木头但还没工作台 → 优先做出来（一个原木就能做 4 木板 → 工作台）
    craft_table: { wantTable: clamp01((logs >= 1 ? 1 : 0) * (hasTable ? 0 : 1) * safeToAct) },
    // 🔴 有工作台、有木料、却没有镐 → 先做木镐。
    //    空手挖石头要 7.5 秒（有木镐 0.75 秒），不做镐就去挖石头等于跟时间过不去。
    craft_tools: {
      // 🔴 不能用 `logs + planks >= 3` 直接比：1 个原木能合成 4 块木板。
      //    实测：她拿着 1 原木 + 2 木棍（正好够做木镐），但条件算成 1 < 3
      //    → 永远不选做工具 → 卡在 gather_wood 循环里。
      // 两种情况都该做工具：
      //   1. 还没有镐
      //   2. 只有木镐，但已经有 3 个圆石 + 2 根木棍 —— 该升级石镐了
      //      （以前只判断"有没有镐"，所以她做出木镐后就永远不再升级）
      wantTools: clamp01(
        (hasTable ? 1 : 0) *
          ((hasPickaxe ? 0 : 1) + (hasWoodPickaxe && !hasStonePickaxe && cobble >= 3 ? 1 : 0) + needBackupTool > 0 ? 1 : 0) *
          toolWorth *
          safeToAct,
      ),
    },
    // 🔴 没镐不挖石头：挖得动但慢到超时，纯浪费。
    // 🔴 前置条件改成"有镐"，不再要求身上还有木头。
    //    原来的 haveWood = logs/4：她木头全用去做工作台和镐了（logs=0），
    //    于是明明有镐也永远不选挖石头 —— 前置条件把正路堵死了。
    gather_stone: {
      wantStone: clamp01(Math.max(stoneDeficit, planNeedCobble * 0.85) * safeToAct * (hasPickaxe ? 1 : 0)),
    },
    /**
     * 挖铁矿 —— 铁器时代的入口。
     *
     * 条件（乘在一起，缺一不可）：
     *   1. 有石镐（木镐挖不动铁矿，会白费一趟）
     *   2. 还没有铁锭 / 铁锭很少（够用了就别再挖）
     *   3. 安全（有怪贴着先别去）
     *
     * 为什么不用"库存缺口 × 权重"而是二值：铁矿是**稀有目标**，
     * 一旦缺就该专门去找，而不是"缺得多一点就多想去一点"。
     */
    mine_iron: {
      wantIron: clamp01(
                (hasStonePickaxe ? 1 : 0) *
          (planNeedIron || Number((w.inv && w.inv.ironIngot) || 0) < 3 ? 1 : 0) *
          safeToAct,
      ),
    },
    get_food: { wantFood: clamp01(foodItemDeficit * hungry) },
    shelter: { wantShelter: clamp01((isNight ? 1 : 0) * dark) },
    follow_player: { playerNear: playerDist >= 999 ? 0 : clamp01(1 - playerDist / 12) },
    // 闲久了就想挖点什么：做得越久没正事，想动手的冲动越强
    // 有 8 个以上圆石、有工作台、还没有熔炉 -> 想做一个
    craft_furnace: { wantFurnace: clamp01((cobble >= 8 && hasTable && !hasFurnace ? 1 : 0) * safeToAct) },
    // 有熔炉（背包里或附近）、有原木、有煤/木炭 -> 想烧木炭
    // 燃料：煤/木炭最好，但**木板也算**（1 块木板能烧 1.5 个）
    // 原来只认煤/木炭 -> 她手里有木板时 smelt 永远不触发。
    smelt: { wantSmelt: clamp01((hasFurnace && logs > 0 && (Number(w.inv && w.inv.coal) > 0 || Number(w.inv && w.inv.charcoal) > 0 || planks > 0) && Number(w.inv && w.inv.charcoal) < 8 ? 1 : 0) * safeToAct) },
    dig_deeper: { wantDig: clamp01(num(w.idleSecs, 0) / 45) },
    return_home: { wantHome },
    idle: { bias: 1 },
  }
}

/* ------------------------------------------------------------ 效用 --- */

/** 单个目标的效用 = Σ w·x */
export function utilityOf(goal, feats, weights) {
  const spec = GOAL_FEATURES[goal]
  const w = (weights && weights[goal]) || DEFAULT_WEIGHTS[goal] || {}
  const x = (feats && feats[goal]) || {}
  let u = 0
  for (const k of spec) u += (Number(w[k]) || 0) * (Number(x[k]) || 0)
  return u
}

/** 所有目标的效用 */
export function goalUtilities(f, weights = DEFAULT_WEIGHTS) {
  const feats = goalFeatureVector(f)
  const out = {}
  for (const g of GOALS) out[g] = utilityOf(g, feats, weights)
  return { feats, utilities: out }
}

/**
 * 选目标。
 *
 * @param {object} f 世界特征
 * @param {object} o
 * @param {object} [o.weights]    权重（默认 DEFAULT_WEIGHTS）
 * @param {string} [o.current]    当前目标（用于滞回，防抖）
 * @param {number} [o.hysteresis] 当前目标加成（默认 0.15）
 * @param {Set<string>|null} [o.blocked] 正在退避的目标（连续失败后被临时屏蔽）
 * @returns {{goal:string, scores:object, features:object, switched:boolean}}
 */
export function chooseGoal(f, { weights = DEFAULT_WEIGHTS, current = null, hysteresis = 0.15, blocked = null } = {}) {
  const { feats, utilities } = goalUtilities(f, weights)
  const scores = { ...utilities }
  // 🔴 滞后奖励只给"效用本来就 > 0"的目标。
  //    以前无条件 +hysteresis：一个效用已经归零的目标（比如已经有工作台了还想做工作台）
  //    会被抬到 0.15，压过 idle 的 0.05 —— 于是永远钉在那个目标上。
  //    实测：她背包里 crafting_table=1，却在 10 分钟里选了 265 次 craft_table，
  //    决策机被这个假目标占满，不砍树也不挖矿。
  if (current && scores[current] > 0) scores[current] += hysteresis

  // 退避：被屏蔽的目标先压到 -Infinity；但如果全被屏蔽，就退回不屏蔽
  // （宁可做一个可能失败的动作，也不要在原地彻底不动）
  if (blocked && blocked.size) {
    let anyLeft = false
    for (const g of GOALS) {
      if (!blocked.has(g)) anyLeft = true
    }
    if (anyLeft) {
      for (const g of GOALS) if (blocked.has(g)) scores[g] = -Infinity
    }
  }

  // 并列时按 GOALS 的固定顺序取第一个，保证确定性
  let best = GOALS[0]
  let bestScore = -Infinity
  for (const g of GOALS) {
    if (scores[g] > bestScore) {
      bestScore = scores[g]
      best = g
    }
  }
  // 🔴 效用 <= 0 的目标不该被执行。
  //    真因：退避会把失败的目标压成 -Infinity，剩下一个效用本来就是 0 的目标
  //    （比如已经有工作台了还想做工作台）—— 它是唯一没被屏蔽的，于是 0 分也能赢。
  //    实测：她 10 分钟选了 252 次 craft_table（table=1），什么都不干。
  //    闲下来是诚实的；假装有事做才是"空转"。
  if (best !== 'idle' && !(bestScore > 0)) {
    const rawIdle = utilities && utilities.idle !== undefined ? utilities.idle : 0
    // 只有在 idle 也没被屏蔽/没更高分时才强制 idle
    if (!(scores.idle > 0) || scores.idle <= bestScore) best = 'idle'
  }
  return {
    goal: best,
    scores: utilities, // 原始分数（不含滞回/屏蔽），便于调试与学习
    features: feats,
    switched: current !== null && current !== best,
  }
}

/* ------------------------------------------------------------ 权重工具 --- */

/** 把权重摊平成 { 'goal.feature': value }，方便存盘/学习 */
export function flattenWeights(weights, template = DEFAULT_WEIGHTS) {
  const out = {}
  for (const g of Object.keys(template)) {
    for (const k of Object.keys(template[g])) out[`${g}.${k}`] = Number(weights?.[g]?.[k]) ?? template[g][k]
  }
  return out
}

/** flattenWeights 的逆操作 */
export function unflattenWeights(flat, template = DEFAULT_WEIGHTS) {
  const out = {}
  for (const g of Object.keys(template)) {
    out[g] = {}
    for (const k of Object.keys(template[g])) {
      const key = `${g}.${k}`
      out[g][k] = Number.isFinite(Number(flat?.[key])) ? Number(flat[key]) : template[g][k]
    }
  }
  return out
}
