/**
 * vocab.mjs — 共享词汇表（单一来源）
 *
 * 为什么要有它：`KEY_ITEMS`（32 项）和 `HOSTILE` 原本在 `brain.mjs` 和
 * `state-encoder.mjs` 里各定义一份。这是典型的分叉隐患——改一处忘另一处，
 * 规则和特征就会悄悄对不上，而且**不报错**，只是行为慢慢变怪。
 *
 * 所以：**凡是两个以上模块都要用到的名词，只能在这里定义一次。**
 * 新增物品/敌对生物时只改这个文件。
 */

/** 关键物品白名单（顺序即特征向量里的顺序；**改顺序 = 换 schema**） */
export const KEY_ITEMS = [
  'oak_log', 'birch_log', 'spruce_log', 'jungle_log', 'acacia_log', 'dark_oak_log',
  'oak_planks', 'birch_planks', 'spruce_planks', 'stick',
  'cobblestone', 'stone', 'coal', 'charcoal', 'iron_ingot', 'torch',
  'crafting_table', 'furnace', 'chest', 'bed',
  'wooden_pickaxe', 'stone_pickaxe', 'iron_pickaxe', 'diamond_pickaxe',
  'wooden_sword', 'stone_sword', 'iron_sword',
  'bread', 'cooked_beef', 'cooked_chicken', 'apple', 'carrot', 'potato',
]

/** 工具等级（用于判断"能不能挖得动"） */
export const TOOL_TIERS = ['wooden', 'stone', 'iron', 'diamond']

/** 敌对生物（见到要跑/打） */
export const HOSTILE = new Set([
  'zombie', 'skeleton', 'creeper', 'spider', 'cave_spider', 'enderman', 'witch',
  'drowned', 'husk', 'stray', 'pillager', 'vindicator', 'ravager', 'slime',
  'magma_cube', 'phantom', 'silverfish', 'blaze', 'ghast', 'wither_skeleton',
])

/** 原木（含 1.12 的 log / 1.13+ 的 xxx_log） */
export const LOG_RE = /(_log$|^log$|_wood$|^wood$)/

/** 石类方块 */
export const STONE_RE = /^(stone|cobblestone|deepslate|andesite|diorite|granite|tuff|calcite)$/

/** 永远不碰的方块 */
export const NEVER_DIG = new Set(['lava', 'flowing_lava', 'fire', 'bedrock', 'water', 'flowing_water'])

/** 去掉 `minecraft:` 前缀（mod 上报的 id 都带前缀，内部一律用裸名） */
export const bare = (id) => String(id || '').replace(/^minecraft:/, '')
