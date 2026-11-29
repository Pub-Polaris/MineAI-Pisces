import { planFor, planWith, expand, describePlan, easiestFirst, RECIPES } from '../brain2/plan.mjs'

let pass = 0
let fail = 0
const t = (name, cond, detail = '') => {
  if (cond) {
    pass += 1
  } else {
    fail += 1
    console.log(`    FAIL ${name}  ${detail}`)
  }
}

/*
 * 算术基准（务必和真实 Minecraft 一致）：
 *   1 原木 -> 4 木板
 *   2 木板 -> 4 木棍
 *   木镐 = 3 木板 + 2 木棍 -> 3 木板 + (2 木板做 4 木棍) = 5 木板 = 2 原木
 *   石镐 = 3 圆石 + 2 木棍 -> 2 木板 = 1 原木
 *   工作台 = 4 木板 = 1 原木
 */

/* ---------------------------------------------------- 展开：算总共要多少 --- */

{
  const e = expand('wooden_pickaxe', 1)
  t('木镐要 2 原木', e.raw.oak_log === 2, JSON.stringify(e.raw))
  t('木镐可造', e.craftable === true)
}

{
  // 2 把镐 = 6 木板 + 4 木棍：6 木板要 2 原木(产 8)，4 木棍要 2 木板(在余量里) -> 3 原木
  const e = expand('wooden_pickaxe', 2)
  t('2 把木镐要 3 原木', e.raw.oak_log === 3, JSON.stringify(e.raw))
}

{
  const e = expand('stone_pickaxe', 1)
  t('石镐要 3 圆石', e.raw.cobblestone === 3, JSON.stringify(e.raw))
  t('石镐要 1 原木做木棍', e.raw.oak_log === 1, JSON.stringify(e.raw))
}

{
  const e = expand('furnace', 1)
  t('熔炉要 8 圆石', e.raw.cobblestone === 8, JSON.stringify(e.raw))
}

{
  const e = expand('crafting_table', 1)
  t('工作台要 1 原木', e.raw.oak_log === 1, JSON.stringify(e.raw))
}

{
  // 5 根木棍 = 2 次合成 = 4 木板 = 1 原木
  const e = expand('stick', 5)
  t('5 根木棍要 1 原木', e.raw.oak_log === 1, JSON.stringify(e.raw))
}

/* ---------------------------------------------------- 规划：缺什么 --- */

{
  const p = planFor('wooden_pickaxe', {}, 1)
  t('空背包做木镐：不可行', p.feasible === false)
  t('空背包做木镐：缺 2 原木', p.missing.oak_log === 2, JSON.stringify(p.missing))
  t('计划话说得清楚', describePlan(p).includes('还差'), describePlan(p))
}

{
  const p = planFor('stone_pickaxe', { cobblestone: 3, oak_log: 1 }, 1)
  t('石镐材料齐 -> feasible', p.feasible === true, JSON.stringify(p.missing))
  t('齐了就说齐了', describePlan(p).includes('齐了'), describePlan(p))
}

{
  const p = planFor('wooden_pickaxe', { birch_log: 1, spruce_log: 1 }, 1)
  t('不同树种合并计算 -> 齐', p.feasible === true, JSON.stringify(p.missing))
}

/* ----------------------------------------- 带背包的规划（会扣已有的中间物） --- */

{
  // 已有 3 木板 + 2 木棍 -> 直接能合，不该再要原木
  const p = planWith('wooden_pickaxe', 1, { planks: 3, stick: 2 })
  t('已有中间物 -> 可行', p.feasible === true, JSON.stringify(p.missing))
  t('已有中间物 -> 只差 1 步', p.steps.wooden_pickaxe === 1, JSON.stringify(p.steps))
}

{
  const p = planWith('wooden_pickaxe', 1, { oak_log: 1 })
  t('1 原木 -> 差 1', p.missing.oak_log === 1, JSON.stringify(p.missing))
  t('1 原木 -> 不可行', p.feasible === false)
}

{
  const p = planWith('wooden_pickaxe', 1, { oak_log: 2 })
  t('2 原木 -> 可行', p.feasible === true, JSON.stringify(p.missing))
}

{
  const p = planWith('stone_pickaxe', 1, { cobblestone: 3, oak_log: 1 })
  t('石镐材料齐 -> 可行', p.feasible === true, JSON.stringify(p.missing))
}

{
  // 1 原木 + 2 木棍：木棍够了，只要再补 3 木板 -> 1 原木就够
  const p = planWith('wooden_pickaxe', 1, { oak_log: 1, stick: 2 })
  t('1 原木 + 2 木棍 -> 可行', p.feasible === true, JSON.stringify(p.missing))
}

/* ---------------------------------------------------- 排序 --- */

{
  const a = planFor('furnace', { cobblestone: 7 }) // 缺 1
  const b = planFor('wooden_pickaxe', {}) // 缺 2
  const sorted = easiestFirst([b, a])
  t('最容易的先排', sorted[0].target === 'furnace', sorted.map((x) => x.target).join(','))
}

/* ---------------------------------------------------- 边界 --- */

{
  const p = planFor('diamond_pickaxe', {}, 1)
  t('不认识的产物不炸', p && typeof p.feasible === 'boolean')
  t('不认识的产物报 blocker', p.blockers.length > 0 || p.feasible === false)
}

{
  t('配方表里没有循环依赖', (() => {
    for (const k of Object.keys(RECIPES)) {
      const e = expand(k, 1)
      if (!e.craftable && e.unknown.some((u) => u.includes('太深'))) return false
    }
    return true
  })())
}

/* ------------------------------------- 余料要还回背包（否则会重复计算） --- */

{
  // 1 木板 + 1 原木：木镐要 3 木板 + 2 木棍
  //   1 原木 -> 4 木板，加上手里 1 块 = 5 块
  //   3 块做镐 + 2 块做棍，刚好用完 -> 什么都不缺
  //   （这就是"余料还回背包"的意义：不还会误报缺 2 个原木）
  const p = planWith('wooden_pickaxe', 1, { planks: 1, oak_log: 1 })
  t('余料复用：什么都不缺', Object.keys(p.missing).length === 0, JSON.stringify(p.missing))
  t('余料复用：可行', p.feasible === true, JSON.stringify(p.missing))
}

{
  // 什么都没：木镐要 2 原木（5 木板 -> 2 次合成）
  const p = planWith('wooden_pickaxe', 1, {})
  t('空包木镐缺 2 原木', p.missing.oak_log === 2, JSON.stringify(p.missing))
}

/* -------------------------------- 产出量必须和 wiki 原文一致（写错过一次） --- */

{
  // 来源：minecraft.wiki/w/Stick  {{Crafting|B2=Any Planks|B3=Any Planks|Output=Stick,4}}
  t('木棍一次产 4 根', RECIPES.stick.__yield === 4, String(RECIPES.stick.__yield))
  // 来源：minecraft.wiki/w/Planks  1 log -> 4 planks
  t('木板一次产 4 块', RECIPES.planks.__yield === 4, String(RECIPES.planks.__yield))
  // 来源：minecraft.wiki/w/Torch  1 stick + 1 coal -> 4 torches
  t('火把一次产 4 个', RECIPES.torch.__yield === 4, String(RECIPES.torch.__yield))
  // 工作台 4 木板、熔炉 8 圆石（无产出倍率）
  t('工作台要 4 木板', RECIPES.crafting_table.planks === 4, JSON.stringify(RECIPES.crafting_table))
  t('熔炉要 8 圆石', RECIPES.furnace.cobblestone === 8, JSON.stringify(RECIPES.furnace))
  // 木镐 3 木板 + 2 木棍（wiki: A1/B1/C1=Any Planks, B2/B3=Stick）
  t('木镐要 3 木板', RECIPES.wooden_pickaxe.planks === 3, JSON.stringify(RECIPES.wooden_pickaxe))
  t('木镐要 2 木棍', RECIPES.wooden_pickaxe.stick === 2, JSON.stringify(RECIPES.wooden_pickaxe))
}

/* -------------------------------- 熔炼链：铁锭不是挖出来的，是烧出来的 --- */

{
  // 铁镐 = 3 铁锭 + 2 木棍。铁锭 <- 铁矿（熔炼）；2 木棍 <- 2 木板 <- 1 原木
  const e = expand('iron_pickaxe', 1)
  t('铁镐要 3 铁矿', e.raw.iron_ore === 3, JSON.stringify(e.raw))
  t('铁镐要 1 原木', e.raw.oak_log === 1, JSON.stringify(e.raw))

  // 空背包想做铁镐 -> 该告诉人"去挖 3 个铁矿"，而不是"要 3 个铁锭"
  const p = planWith('iron_pickaxe', 1, { cobblestone: 20, oak_log: 4 })
  t('缺的是铁矿不是铁锭', p.missing.iron_ore === 3, JSON.stringify(p.missing))

  // 已经有铁锭 -> 直接可行
  const p2 = planWith('iron_pickaxe', 1, { iron_ingot: 3, oak_log: 4 })
  t('有铁锭就可行', p2.feasible === true, JSON.stringify(p2.missing))

  // 桶 = 3 铁锭 <- 3 铁矿
  const b = expand('bucket', 1)
  t('桶要 3 铁矿', b.raw.iron_ore === 3, JSON.stringify(b.raw))

  // 床 = 3 羊毛 + 3 木板
  const bed = expand('bed', 1)
  t('床要 3 羊毛', bed.raw.wool === 3, JSON.stringify(bed.raw))
}

console.log(`\n  plan: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)
