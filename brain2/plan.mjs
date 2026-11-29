/**
 * L2 规划层：合成链路的精确搜索。
 *
 * 为什么要有它：决策层（L1）只会问"我现在想要什么"，但不知道**要多久能拿到**。
 * 于是出现两种病：
 *   1. 目标层说"做石镐"，实际要 3 圆石 + 2 木棍 + 2 木板 —— 手里只有 1 个圆石时
 *      它照样想，然后 ensure() 一路递归失败，最后报一句含糊的"材料不足"。
 *   2. 反过来，材料真的都够时，她也说不出"还差什么"，只能闷头试。
 *
 * 这一层只做纯算术：给定目标、背包、配方表，算出
 *   - 总共需要多少原始材料
 *   - 现在缺什么、缺几个
 *   - 能不能在这个背包下做成（不考虑熔炼等需要炉子的步骤）
 *
 * 为什么不用 MCTS：这个空间小、确定、无随机 —— 精确搜索更准更快。
 * （MCTS 是给"无法穷举"的情况用的。）
 *
 * ⚠️ 这里刻意不碰游戏状态：纯函数，可单测。
 */

/**
 * 配方表。每种产物给出「1 次合成需要什么」，`__yield` 是产出数量（默认 1）。
 * 只收录她真的会用到的，不做全量（全量走 mod 的配方查询）。
 *
 * 数据来源：minecraft.wiki 的 `{{Crafting}}` 模板原文（逐条核对过，2026-11-29）
 *   https://minecraft.wiki/w/Crafting_Table   A2/B2/A3/B3=Any Planks -> Crafting Table
 *   https://minecraft.wiki/w/Stick            B2/B3=Any Planks      -> Stick,4
 *   https://minecraft.wiki/w/Wooden_Pickaxe   A1/B1/C1=Planks + B2/B3=Stick -> Wooden Pickaxe
 *   https://minecraft.wiki/w/Planks           1 log -> 4 planks
 *
 * 🔴 这里的 `__yield` 极其重要，写错过一次：
 *    把 planks 当成 1 原木 -> 1 木板，木镐成本就被算成 5 原木（实际 2 原木）。
 *    凡是「一次合成产出多个」的配方，都必须显式写 __yield。
 */
export const RECIPES = {
  // 1 原木 -> 4 木板
  planks: { oak_log: 1, __yield: 4 },
  // 2 木板 -> 4 木棍
  stick: { planks: 2, __yield: 4 },
  // 4 木板
  crafting_table: { planks: 4 },
  // 8 圆石
  furnace: { cobblestone: 8 },
  chest: { planks: 8 },
  // 3 木板 + 2 木棍
  wooden_pickaxe: { planks: 3, stick: 2 },
  // 3 圆石 + 2 木棍
  stone_pickaxe: { cobblestone: 3, stick: 2 },
  // 2 木板 + 1 木棍
  wooden_sword: { planks: 2, stick: 1 },
  stone_sword: { cobblestone: 2, stick: 1 },
  wooden_axe: { planks: 3, stick: 2 },
  stone_axe: { cobblestone: 3, stick: 2 },
  // 1 木棍 + 1 煤 -> 4 火把
  torch: { stick: 1, coal: 1, __yield: 4 },
  // ↓↓ 以下同样按 wiki 原文核对（同一次抓取） ↓↓
  // Iron Pickaxe  A1/B1/C1=Iron Ingot + B2/B3=Stick
  iron_pickaxe: { iron_ingot: 3, stick: 2 },
  // Iron Sword    B1/B2=Iron Ingot + B3=Stick
  iron_sword: { iron_ingot: 2, stick: 1 },
  iron_axe: { iron_ingot: 3, stick: 2 },
  // Bucket        A2/C2/B3=Iron Ingot (3 个摆成 V)
  bucket: { iron_ingot: 3 },
  // Bed           A2/B2/C2=Matching Wool + A3/B3/C3=Any Planks
  bed: { wool: 3, planks: 3 },
}

/**
 * 熔炼表：输入 -> 产出（1 换 1，燃料另算）。
 *
 * 为什么需要它：`iron_ingot` 一直被当成"原始材料"，于是规划器给出
 * 「做铁镐要 3 个铁锭」，但不会说这 3 个铁锭从哪来。
 * 有了这张表，它就能一路拆到「3 个铁矿 + 燃料」。
 *
 * 来源：minecraft.wiki/w/Smelting（2026-11-29 核对）
 * 注意：原木烧成木炭是任意木头都行，这里用 oak_log 代表「任意原木」。
 */
export const SMELT = {
  iron_ore: 'iron_ingot',
  raw_iron: 'iron_ingot',
  copper_ore: 'copper_ingot',
  raw_copper: 'copper_ingot',
  gold_ore: 'gold_ingot',
  raw_gold: 'gold_ingot',
  sand: 'glass',
  cobblestone: 'stone',
  oak_log: 'charcoal',
  clay_ball: 'brick',
}

/** 认作"原始材料"的东西：不再往下拆 */
const RAW = new Set([
  'oak_log', 'birch_log', 'spruce_log', 'jungle_log', 'acacia_log', 'dark_oak_log',
  'cobblestone', 'coal', 'charcoal', 'wool', 'sand', 'clay_ball',
  // 矿石是叶子节点（熔炼链的尽头）
  'iron_ore', 'copper_ore', 'gold_ore', 'raw_iron', 'raw_copper', 'raw_gold', 'clay',
])

/** 反查：某个产物能不能靠熔炼得到（返回输入物） */
function smeltSource(item) {
  for (const [inp, out] of Object.entries(SMELT)) {
    if (out === item) return inp
  }
  return null
}

/** 背包里各种原木统一当成 oak_log 算（都是木头） */
function normalize(inv) {
  const out = {}
  for (const [k, v] of Object.entries(inv || {})) {
    const n = Number(v) || 0
    if (n <= 0) continue
    if (/_log$/.test(k)) out.oak_log = (out.oak_log || 0) + n
    else out[k] = (out[k] || 0) + n
  }
  return out
}

/**
 * 把「需要 n 个 target」展开成原始材料需求表。
 * @returns {{raw: Record<string, number>, craftable: boolean, unknown: string[]}}
 */
export function expand(target, n = 1, depth = 0) {
  if (depth > 12) return { raw: {}, craftable: false, unknown: [`${target}(太深)`] }
  const recipe = RECIPES[target]
  if (!recipe) {
    // 没有合成配方：可能是原始材料，也可能是**熔炼**产物
    // （铁锭不是挖出来的，是烧铁矿来的 —— 以前把它当原始材料，规划器就不会说"要先挖矿"）
    if (!RAW.has(target)) {
      const src = smeltSource(target)
      if (src) {
        const sub = expand(src, n, depth + 1)
        return { raw: sub.raw, craftable: sub.craftable, unknown: sub.unknown, smelted: sub.smelted || [target] }
      }
    }
    return { raw: { [target]: n }, craftable: true, unknown: [] }
  }
  const yieldN = Number(recipe.__yield) || 1
  const times = Math.ceil(n / yieldN)
  const raw = {}
  const unknown = []
  let craftable = true
  for (const [ing, cnt] of Object.entries(recipe)) {
    if (ing === '__yield') continue
    const sub = expand(ing, (Number(cnt) || 0) * times, depth + 1)
    craftable = craftable && sub.craftable
    unknown.push(...sub.unknown)
    for (const [k, v] of Object.entries(sub.raw)) raw[k] = (raw[k] || 0) + v
  }
  return { raw, craftable, unknown }
}

/**
 * 规划：为了做出 target ×n，现在缺什么。
 *
 * @param {string} target
 * @param {Record<string, number>} inv 背包计数（裸名）
 * @param {number} n
 * @returns {{
 *   target: string, need: number,
 *   cost: Record<string, number>,    // 总共要多少原始材料
 *   missing: Record<string, number>, // 现在缺多少
 *   feasible: boolean,               // 缺的全都能靠采集/已有补上
 *   blockers: string[]               // 缺但不知道该去哪弄的东西
 * }}
 */
export function planFor(target, inv, n = 1) {
  const bag = normalize(inv)
  let cost
  let unknowns = []
  if (RECIPES[target] || RAW.has(target)) {
    const e = expand(target, n)
    cost = e.raw
    unknowns = e.unknown
  } else {
    // 不认识的产物：当作 1:1（比如 mod 侧才能查的配方）
    cost = { [target]: n }
  }
  const missing = {}
  for (const [k, want] of Object.entries(cost)) {
    const have = bag[k] || 0
    if (have < want) missing[k] = want - have
  }
  const known = new Set([...Object.keys(RECIPES), ...RAW])
  const blockers = Object.keys(missing).filter((k) => !known.has(k))
  return {
    target,
    need: n,
    cost,
    missing,
    feasible: Object.keys(missing).length === 0,
    blockers: blockers.concat(unknowns),
  }
}

/**
 * 带背包的递归规划：优先消耗已有的中间产物。
 *
 * 和 planFor 的区别：
 *   planFor  只看"总共要多少原始材料"，会高估（她已经有木板时还算成要原木）
 *   planWith 从背包里**真的扣**，扣不到了才继续往下拆
 *
 * 返回 {missing, steps}：
 *   missing 真的还缺的原始材料
 *   steps   需要合成几次：{ item: 次数 }（用来看"还差几步"）
 */
export function planWith(target, n, inv, depth = 0) {
  const bag = normalize(inv)
  const steps = {}
  const missing = {}
  const unknown = []
  let ok = true

  const take = (item, want, d) => {
    if (d > 12) {
      missing[item] = (missing[item] || 0) + want
      ok = false
      return
    }
    const have = bag[item] || 0
    const use = Math.min(have, want)
    bag[item] = have - use
    let rest = want - use
    if (rest <= 0) return
    const recipe = RECIPES[item]
    if (!recipe) {
      // 没有合成配方：先看能不能靠熔炼拿到（铁锭 <- 铁矿）
      if (!RAW.has(item)) {
        const src = smeltSource(item)
        if (src) {
          take(src, rest, d + 1)
          return
        }
      }
      // 原始材料或完全不认识的 —— 都算"缺"
      missing[item] = (missing[item] || 0) + rest
      if (!RAW.has(item)) unknown.push(item)
      ok = false
      return
    }
    const yieldN = Number(recipe.__yield) || 1
    const times = Math.ceil(rest / yieldN)
    steps[item] = (steps[item] || 0) + times
    // 🔴 一次合成产出的余料要**还回背包**给后面的兄弟节点用。
    //    不还的话会重复计算：她 1 木板 + 1 原木时，
    //    "木镐要 3 木板" 与 "2 木棍要 2 木板" 会各算一次原木 → 报缺 2 个（实际只缺 1 个）。
    //    （1 原木产 4 木板，做 3 个镐料 + 2 个木棍料刚好用完。）
    const surplus = times * yieldN - rest
    if (surplus > 0) bag[item] = (bag[item] || 0) + surplus
    for (const [ing, cnt] of Object.entries(recipe)) {
      if (ing === '__yield') continue
      take(ing, (Number(cnt) || 0) * times, d + 1)
    }
  }

  take(target, n, depth)
  return { missing, steps, feasible: ok, blockers: unknown }
}

/** 给人看的一句话："还差 2 圆石、1 原木" */
export function describePlan(plan) {
  if (!plan) return ''
  if (plan.feasible) return `${plan.target} 的材料齐了`
  const parts = Object.entries(plan.missing).map(([k, v]) => `${v} ${k.replace(/_/g, ' ')}`)
  return `做 ${plan.target} 还差 ${parts.join('、')}`
}

/** 按"缺什么最急"排序：缺的种类少、数量少的优先（更容易立刻补齐） */
export function easiestFirst(plans) {
  return [...plans].sort((a, b) => {
    if (a.feasible !== b.feasible) return a.feasible ? -1 : 1
    const ak = Object.keys(a.missing).length
    const bk = Object.keys(b.missing).length
    if (ak !== bk) return ak - bk
    const av = Object.values(a.missing).reduce((s, x) => s + x, 0)
    const bv = Object.values(b.missing).reduce((s, x) => s + x, 0)
    return av - bv
  })
}
