/**
 * L0 反射层（Java `Reflex.java` 的对应实现）
 *
 * 语义是否决：危险时先保命，目标层挂起。
 */
export const REFLEX_RULES = [
  {
    name: 'void_fall',
    when: (f) => f.y < -60,
    action: { type: 'stop', reason: 'void_fall' },
  },
  {
    name: 'drowning',
    when: (f) => f.inWater && f.y < 62,
    action: { type: 'jump' },
  },
  {
    name: 'lava_below',
    when: (f) => String(f.below || '').includes('lava'),
    action: { type: 'flee', distance: 8 },
  },
  {
    name: 'low_hp_eat',
    when: (f) => f.hp < 10 && f.foodItems > 0 && f.food < 18 && f.hostileDist >= 6,
    action: { type: 'eat' },
  },
  {
    name: 'critical_hp',
    when: (f) => f.hp <= 6 && f.hostileDist < 10,
    action: { type: 'flee', distance: 10 },
  },
  {
    name: 'hungry',
    when: (f) => f.food <= 10 && f.foodItems > 0,
    action: { type: 'eat' },
  },
  {
    name: 'low_hp_hunt',
    when: (f) => f.hp < 14 && f.food < 18 && f.foodItems === 0 && f.hostileDist > 8 && !f.isNight,
    action: { type: 'hunt' },
  },
]

export function checkReflex(f) {
  if (!f) return null
  for (const r of REFLEX_RULES) {
    let hit = false
    try {
      hit = Boolean(r.when(f))
    } catch {
      hit = false
    }
    if (hit) return { name: r.name, action: { ...r.action } }
  }
  return null
}
