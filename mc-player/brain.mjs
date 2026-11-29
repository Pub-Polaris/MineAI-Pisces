/**
 * brain.mjs — Minecraft 决策机（L1 层）
 *
 * 设计目标（对应计划 §2/§3/§4/§5）：
 *   1. 把世界编码成**纯数值特征向量**，不经过自然语言 → 将来可以直接喂 MLP。
 *   2. 用**优先级规则表**决策。命中且唯一 → 直接执行；否则 ESCALATE。
 *   3. **ESCALATE 是一等公民**：它自己知道"我不懂"，而不是硬猜。
 *   4. 每次决策落一行记录，供后续分析（以及将来训 MLP 的监督数据）。
 *
 * 这一层跑在 Node 里，10Hz，零 token。LLM 只在 ESCALATE 时才有开销。
 */

import fs from 'node:fs'
import path from 'node:path'

/* ------------------------------------------------------------------ 常量 --- */
// 🔴 单一来源：物品/生物词汇表只在 brain2/vocab.mjs 定义一次。
//    这里 re-export 是为了兼容老调用方（index.js 仍从 brain.mjs import）。
export {
  KEY_ITEMS,
  HOSTILE,
  TOOL_TIERS,
  NEVER_DIG,
  LOG_RE,
  STONE_RE,
  bare,
} from '../brain2/vocab.mjs'

import { KEY_ITEMS as KEY_ITEMS_V, HOSTILE as HOSTILE_V } from '../brain2/vocab.mjs'
import { decideLayered } from '../brain2/decide.mjs'
// 内部用局部名，避免和 re-export 冲突
const KEY_ITEMS = KEY_ITEMS_V
const HOSTILE = HOSTILE_V

/** 木板所有种类之和（1.13+ 是 oak_planks / birch_planks…，不是 planks） */
const plankSum = (counts) =>
  Object.entries(counts).filter(([k]) => /_planks$/.test(k)).reduce((s, [, v]) => s + v, 0)

/* -------------------------------------------------------------- 特征编码 --- */

function safe(fn, fallback) {
  try {
    const v = fn()
    return v === undefined || v === null ? fallback : v
  } catch {
    return fallback
  }
}

/**
 * 把 bot 状态编码成特征向量（纯数值 + 少量离散枚举）。
 * @returns {object} 见计划 §3.1
 */
export function encodeFeatures(bot) {
  const p = safe(() => bot.entity.position, null)
  const inv = safe(() => bot.inventory.items(), [])

  // 背包：白名单计数
  const counts = {}
  for (const name of KEY_ITEMS) counts[name] = 0
  for (const it of inv) {
    if (counts[it.name] === undefined) continue
    counts[it.name] += it.count || 0
  }
  const logCount = KEY_ITEMS.filter((n) => n.endsWith('_log')).reduce((s, n) => s + counts[n], 0)

  // 最近的敌对生物（只取 16 格内最近一只）
  let hostile = { kind: null, dist: 999, dx: 0, dz: 0 }
  let player = { dist: 999, dx: 0, dz: 0, name: null }
  if (p) {
    for (const e of Object.values(safe(() => bot.entities, {}) || {})) {
      if (!e || !e.position || !e.name) continue
      const d = safe(() => p.distanceTo(e.position), 999)
      if (e.type === 'player' && e.username && e.username !== bot.username) {
        if (d < player.dist) player = { dist: d, dx: e.position.x - p.x, dz: e.position.z - p.z, name: e.username }
      } else if (HOSTILE.has(e.name)) {
        if (d < hostile.dist) hostile = { kind: e.name, dist: d, dx: e.position.x - p.x, dz: e.position.z - p.z }
      }
    }
  }

  // 脚下方块 / 头顶 / 水
  let below = null
  let above = null
  let inWater = false
  if (p) {
    below = safe(() => bot.blockAt(p.offset(0, -1, 0))?.name ?? null, null)
    above = safe(() => bot.blockAt(p.offset(0, 1, 0))?.name ?? null, null)
    inWater = safe(() => {
      const b = bot.blockAt(p.offset(0, 0, 0))
      return b && /water/.test(b.name)
    }, false)
  }

  const t = safe(() => bot.time.timeOfDay, 0)
  // MC 时间：0=日出 6000=正午 13000=日落 18000=午夜
  const isNight = t > 13000 && t < 23000

  return {
    // self
    hp: safe(() => bot.health, 20),
    food: safe(() => bot.food, 20),
    y: p ? +p.y.toFixed(1) : 0,
    onGround: safe(() => bot.entity.onGround, true),
    inWater,
    isNight,
    timeOfDay: t,
    light: safe(() => {
      const b = bot.blockAt(bot.entity.position.offset(0, 1, 0))
      return b ? b.light ?? -1 : -1
    }, -1),
    // 背包摘要（关键几项单独提出来，方便规则直接读）
    inv: {
      logs: logCount,
      cobble: counts.cobblestone,
      planks: plankSum(counts),
      sticks: counts.stick,
      coal: counts.coal,
      torch: counts.torch,
      table: counts.crafting_table,
      pickaxe: counts.wooden_pickaxe + counts.stone_pickaxe,
      food:
        counts.bread + counts.cooked_beef + counts.cooked_chicken + counts.apple,
    },
    counts,
    // env
    hostile,
    player,
    below,
    above,
  }
}

/* ---------------------------------------------------------------- 规则表 --- */
/*
 * 每条规则：{ id, when(f) -> bool, act, priority, note }
 * 优先级从高到低求值，取第一个满足的。同优先级同时命中视为冲突 → ESCALATE。
 */

export const DEFAULT_RULES = [
  // ── 保命 ────────────────────────────────────────────────
  {
    id: 'drown',
    priority: 100,
    when: (f) => f.inWater && f.y < 62 && f.onGround === false,
    act: { type: 'SURFACE' },
    note: '在水下就浮上来',
  },
  {
    id: 'flee_when_low',
    priority: 96,
    when: (f) => f.hp <= 6 && f.hostile.dist < 10,
    act: (f) => ({ type: 'FLEE', from: f.hostile, reason: 'hp_low' }),
    note: '血量低于 6 且怪在 10 格内 → 跑',
  },
  {
    id: 'eat_when_hungry',
    priority: 92,
    when: (f) => f.food <= 6 && f.inv.food > 0,
    act: { type: 'EAT' },
  },
  {
    id: 'avoid_lava_below',
    priority: 90,
    when: (f) => f.below && /lava/.test(f.below),
    act: { type: 'MOVE_AWAY', dist: 8 },
    note: '脚下是岩浆 → 先离开',
  },
  {
    id: 'fight_when_safe',
    priority: 70,
    when: (f) => f.hostile.dist < 4 && f.hp > 12,
    act: (f) => ({ type: 'ATTACK', target: f.hostile }),
    note: '血还够就不用跑，打掉贴脸的怪',
  },
  {
    id: 'shelter_at_night',
    priority: 66,
    when: (f) => f.isNight && f.light >= 0 && f.light < 7 && f.hostile.dist > 12,
    // 夜间庇护是情境性决策（回家？挖洞？点灯？跟着玩家？）——交棒给 LLM 更合适
    act: { type: 'ESCALATE', reason: 'night_shelter' },
    note: '夜里太黑又没怪 → 问 LLM 怎么办',
  },

  // ── 采集（活着没事干就干活）──────────────────────────────
  {
    id: 'gather_wood',
    priority: 60,
    when: (f) => f.inv.logs < 8 && f.hp > 10 && (!f.isNight || f.light >= 7),
    act: { type: 'GATHER', kind: 'log', count: 8 - 0 },
    note: '木头不够就砍树',
  },
  {
    id: 'gather_stone',
    priority: 50,
    when: (f) => f.inv.logs >= 4 && f.inv.cobble < 16 && f.hp > 10,
    act: { type: 'GATHER', kind: 'stone', count: 16 },
  },
  {
    id: 'idle',
    priority: 1,
    when: () => true,
    act: { type: 'IDLE' },
    note: '兜底：什么都不做，绝不瞎动',
  },
]

/**
 * 保命规则永不退避 —— 否则"血快没了"被退避就等于没人救。
 * 退避只该作用于「干不成活的重复尝试」，不该作用于「命悬一线」。
 */
const CRITICAL_RULES = new Set(['drown', 'flee_when_low', 'eat_when_hungry', 'avoid_lava_below'])
for (const r of DEFAULT_RULES) {
  if (CRITICAL_RULES.has(r.id)) r.critical = true
}

/**
 * 规则求值。
 * @param {Set<string>|null} blocked 正在退避的规则 id（连续失败后暂时禁用）
 * @returns {{kind:'act'|'escalate'|'idle', action?, reason?, candidates?}}
 */
export function decide(features, rules = DEFAULT_RULES, cfg = {}, blocked = null) {
  // 引擎切换：默认走分层（反射 + 效用目标），可退回旧的规则表做 A/B 对比
  const engine = (cfg && cfg.decisionEngine) || 'layered'
  if (engine === 'layered' && rules === DEFAULT_RULES) {
    // 退避集合里的 id 是规则名（分层下形如 'goal:gather_wood'），映射回目标名
    let goalBlocked = null
    if (blocked && blocked.size) {
      goalBlocked = new Set()
      for (const id of blocked) goalBlocked.add(String(id).replace(/^goal:/, ''))
    }
    return decideLayered(features, { blocked: goalBlocked })
  }

  const matched = []
  for (const r of rules) {
    // 连续失败的规则先歇着，换下一条，别 10Hz 空转。
    // 但保命规则（critical）永不跳过：宁可重复保命，也不能因为退避而等死。
    if (blocked && blocked.has(r.id) && !r.critical) continue
    let ok = false
    try {
      ok = Boolean(r.when(features))
    } catch {
      ok = false
    }
    if (ok) matched.push(r)
  }

  if (matched.length === 0) {
    return { kind: 'escalate', reason: 'no_rule_match', candidates: [] }
  }

  // 按优先级降序
  matched.sort((a, b) => b.priority - a.priority)
  const top = matched[0]
  const ties = matched.filter((r) => r.priority === top.priority)

  // 冲突：同优先级多条同时命中，且动作不同
  if (ties.length > 1) {
    const sigs = new Set(ties.map((r) => JSON.stringify(typeof r.act === 'function' ? r.act(features) : r.act)))
    if (sigs.size > 1) {
      return {
        kind: 'escalate',
        reason: 'conflict',
        candidates: ties.map((r) => ({ rule: r.id, priority: r.priority, act: typeof r.act === 'function' ? r.act(features) : r.act })),
      }
    }
  }

  const act = typeof top.act === 'function' ? top.act(features) : top.act
  if (!act || !act.type) {
    return { kind: 'escalate', reason: 'invalid_action', candidates: [] }
  }
  // 规则可以主动"交棒给 LLM"（比如夜间庇护所这种情境性决策）
  if (act.type === 'ESCALATE') {
    return { kind: 'escalate', reason: act.reason || 'rule_escalated', rule: top.id, candidates: [] }
  }
  if (act.type === 'IDLE') return { kind: 'idle', rule: top.id }
  return { kind: 'act', rule: top.id, priority: top.priority, action: act }
}

/* ---------------------------------------------------------------- 记录器 --- */

/**
 * 情境签名：把与决策相关的特征粗量化成一个短字符串。
 *
 * 用途：同一个情形持续存在时（比如"天黑了、什么材料都没有"会持续几分钟），
 * 不该每 60 秒就重新求援一次——那等于烧 token。只有**情境变了**才重新问。
 */
export function featureSignature(reason, f) {
  const b = (v, step) => Math.floor((Number(v) || 0) / step)
  const hostile = f.hostile && f.hostile.dist < 12 ? 'h' + b(f.hostile.dist, 4) : 'none'
  return [
    reason,
    'hp' + b(f.hp, 4),
    'fd' + b(f.food, 4),
    f.isNight ? 'night' : 'day',
    'y' + b(f.y, 8),
    'lg' + b(f.inv && f.inv.logs, 4),
    'cb' + b(f.inv && f.inv.cobble, 8),
    hostile,
    'lt' + b(f.light, 4),
    f.inWater ? 'wet' : 'dry',
  ].join('|')
}

export class DecisionLog {
  constructor(dir, emit) {
    this.dir = dir
    this.emit = emit
    this.file = null
    this.stream = null
    try {
      fs.mkdirSync(dir, { recursive: true })
    } catch {
      /* ignore */
    }
  }

  _ensure() {
    if (this.stream) return
    const now = new Date()
    const stamp = `${now.getFullYear()}${String(now.getMonth() + 1).padStart(2, '0')}${String(now.getDate()).padStart(2, '0')}-${String(now.getHours()).padStart(2, '0')}`
    this.file = path.join(this.dir, `decisions-${stamp}.jsonl`)
    try {
      this.stream = fs.createWriteStream(this.file, { flags: 'a' })
    } catch (e) {
      this.emit?.('warn', `决策日志打开失败：${(e && e.message) || e}`)
    }
  }

  write(rec) {
    this._ensure()
    if (!this.stream) return
    try {
      this.stream.write(JSON.stringify(rec) + '\n')
    } catch {
      /* ignore */
    }
  }

  close() {
    try {
      this.stream?.end()
    } catch {
      /* ignore */
    }
    this.stream = null
  }
}

/* ------------------------------------------------------------------ 主循环 --- */

export class Brain {
  /**
   * @param {object} deps
   * @param {object} deps.cfg        插件配置
   * @param {object} deps.state      插件的 state（要读 state.bot）
   * @param {Function} deps.alive    判断 bot 是否可用
   * @param {Function} deps.exec     async (action) => result  执行动作
   * @param {Function} deps.escalate async (packet) => void    上报给 LLM
   * @param {Function} deps.encode   可选，默认 encodeFeatures
   * @param {Function} deps.emit     日志
   * @param {DecisionLog} deps.log   决策记录
   */
  constructor(deps) {
    this.deps = deps
    this.timer = null
    this.busy = false
    this.pausedUntil = 0
    this.lastEscalateAt = 0
    this.escalateReasons = new Map()
    /** 规则 id → { count: 连续失败次数, until: 退避到什么时候 } */
    this.failStreak = new Map()
    this.stats = { ticks: 0, acted: 0, idled: 0, escalated: 0, failed: 0, backedOff: 0, byRule: {} }
    this.lastDecision = null
  }

  /** 当前正在退避的规则集合 */
  blockedRules() {
    const now = Date.now()
    const out = new Set()
    for (const [id, st] of this.failStreak) {
      if (st.until > now) out.add(id)
    }
    return out
  }

  /** 一次执行算不算失败 */
  static isFailure(result) {
    if (!result) return true
    if (result.ok === false) return true
    if (result.skipped) return true
    if (result.did && result.mined === 0) return true
    return false
  }

  /**
   * 记账连续失败。连续失败会指数退避，退到头就交棒给 LLM ——
   * 否则会出现「10Hz 反复做一个必失败的动作」这种空转。
   */
  recordOutcome(rule, failed) {
    const cfg = this.deps.cfg || {}
    const st = this.failStreak.get(rule) || { count: 0, until: 0 }
    if (!failed) {
      if (st.count > 0) this.failStreak.set(rule, { count: 0, until: 0 })
      return
    }
    st.count += 1
    this.stats.failed += 1
    const threshold = Number(cfg.failBackoffAfter) || 3
    const base = Number(cfg.failBackoffMs) || 20000
    if (st.count >= threshold) {
      // 3 次 → 20s，4 次 → 40s，5 次 → 80s，封顶 120s
      const backoff = Math.min(Number(cfg.failBackoffMaxMs) || 120000, base * Math.pow(2, st.count - threshold))
      st.until = Date.now() + backoff
      this.stats.backedOff += 1
      this.deps.emit?.('info', `规则 ${rule} 连失败 ${st.count} 次，退避 ${Math.round(backoff / 1000)}s`)
    }
    this.failStreak.set(rule, st)
  }

  get intervalMs() {
    return Math.max(50, Number(this.deps.cfg?.brainHz || 10) * 0 + 100) // 10Hz
  }

  start() {
    if (this.timer) return
    this.timer = setInterval(() => {
      this.tick().catch(() => {})
    }, 100)
    this.deps.emit?.('info', '决策机已启动（10Hz）')
  }

  stop() {
    if (this.timer) {
      clearInterval(this.timer)
      this.timer = null
    }
    this.deps.log?.close()
  }

  /** 模型正在直接操作时让路，避免和工具抢控制权 */
  pause(ms = 20000) {
    this.pausedUntil = Date.now() + ms
  }

  resume() {
    this.pausedUntil = 0
  }

  async tick() {
    const { cfg, state, alive, exec, escalate, emit, log } = this.deps
    if (cfg.brainEnabled === false) return
    if (Date.now() < this.pausedUntil) return
    if (this.busy) return
    // 后端可用性由 deps.ready 判定（可能是 mineflayer，也可能是真实客户端 mod）
    const ready = this.deps.ready ? this.deps.ready() : alive(state.bot)
    if (!ready) return

    this.busy = true
    this.stats.ticks += 1
    const started = Date.now()

    try {
      const features = (this.deps.encode || encodeFeatures)(state.bot)
      const blocked = this.blockedRules()
      // 🔴 允许外部注入决策函数。
      //    index.js 会带版本戳动态加载 brain2/*，否则插件热重载只会刷新入口模块，
      //    静态 import 的子模块仍命中 Node 的 ESM 缓存 —— 改了代码却跑旧逻辑。
      const decision = this.deps.decide
        ? this.deps.decide(features, { cfg, blocked })
        : decide(features, this.deps.rules || DEFAULT_RULES, cfg, blocked)
      this.lastDecision = { ...decision, at: started }

      if (decision.kind === 'idle') {
        this.stats.idled += 1
        return
      }

      if (decision.kind === 'escalate') {
        const key = decision.reason + ':' + (decision.rule || '')
        const sig = featureSignature(decision.reason, features)
        const now = Date.now()
        const rec = this.escalateReasons.get(key)

        // 情境没变 → 长时间不重复问；情境变了 → 短去重后可以再问
        const sameSigMs = Number(cfg.escalateRepeatMs) || 300000
        const diffSigMs = Number(cfg.escalateDedupMs) || 60000
        if (rec) {
          const wait = rec.sig === sig ? sameSigMs : diffSigMs
          if (now - rec.at < wait) return
        }
        // 每分钟硬限流
        const perMin = Number(cfg.maxEscalatePerMinute) || 12
        if (now - this.lastEscalateAt < 60000 / perMin) return

        this.escalateReasons.set(key, { at: now, sig })
        this.lastEscalateAt = now
        this.stats.escalated += 1
        if (escalate) await escalate({ features, decision })
        log?.write({ t: now, kind: 'escalate', reason: decision.reason, sig, candidates: decision.candidates, features })
        return
      }

      // kind === 'act'
      this.busy = true
      const result = await exec(decision.action, features)
      this.stats.acted += 1
      this.stats.byRule[decision.rule] = (this.stats.byRule[decision.rule] || 0) + 1

      const failed = Brain.isFailure(result)
      this.recordOutcome(decision.rule, failed)

      // 连续失败到上限 → 别再自己死磕，交棒给 LLM 换策略
      const st = this.failStreak.get(decision.rule)
      const giveUpAfter = Number(cfg.failEscalateAfter) || 6
      if (failed && st && st.count >= giveUpAfter) {
        const key = 'stuck:' + decision.rule
        const now2 = Date.now()
        const rec2 = this.escalateReasons.get(key)
        const waitMs = Number(cfg.escalateRepeatMs) || 300000
        if (!rec2 || now2 - rec2.at >= waitMs) {
          this.escalateReasons.set(key, { at: now2, sig: 'stuck' })
          this.stats.escalated += 1
          if (escalate) {
            await escalate({
              features,
              decision: {
                kind: 'escalate',
                reason: 'stuck_action',
                rule: decision.rule,
                candidates: [{ action: decision.action, failedTimes: st.count, lastResult: result }],
              },
            })
          }
          log?.write({ t: started, kind: 'escalate', reason: 'stuck_action', rule: decision.rule, failedTimes: st.count })
        }
      }

      log?.write({
        t: started,
        kind: 'act',
        rule: decision.rule,
        priority: decision.priority,
        action: decision.action,
        failed,
        result: result === undefined ? null : result,
        features,
      })
    } catch (e) {
      emit?.('warn', `决策机出错：${(e && e.message) || e}`)
    } finally {
      this.busy = false
    }
  }
}
