/**
 * ClientModBody —— 把 dshmc 客户端 mod 的旧 BridgeClient 状态包成 Body Contract。
 *
 * 旧协议：客户端每 ~250ms POST 一个状态 JSON，响应里带 commands[]（CommandExecutor 执行）。
 * 这里只做映射；决策由 SakuraBrain 做。
 */
import { DEFAULT_CAPABILITIES, makeResult } from '../contract/body-contract.mjs'

const HOSTILE = ['zombie', 'skeleton', 'creeper', 'spider', 'enderman', 'witch', 'slime', 'phantom', 'drowned', 'husk', 'stray']
const ANIMAL = ['cow', 'pig', 'sheep', 'chicken', 'rabbit']
const FOOD = ['bread', 'cooked_beef', 'cooked_porkchop', 'cooked_mutton', 'cooked_chicken',
  'cooked_rabbit', 'cooked_cod', 'cooked_salmon', 'baked_potato', 'apple', 'carrot',
  'golden_apple', 'beef', 'porkchop', 'mutton', 'chicken', 'rabbit', 'cod', 'salmon', 'potato']
const strip = (s) => String(s || '').replace(/^minecraft:/, '')

export class ClientModBody {
  constructor({ log = console.log } = {}) {
    this.log = log
    this.state = null
    this.home = { x: 0, z: 0 }
    this.commands = []
    this.seq = 0
    this.capabilities = [...DEFAULT_CAPABILITIES, 'eat', 'flee', 'jump', 'hunt', 'gather']
  }

  updateState(state) {
    this.state = state || {}
    const h = this.state.home
    if (h && Number.isFinite(h.x) && Number.isFinite(h.z)) this.home = { x: h.x, z: h.z }
  }

  drain() {
    const out = this.commands
    this.commands = []
    return out
  }

  get alive() {
    return Boolean(this.state?.inWorld && this.state?.player && this.state.player.health > 0)
  }

  observe() {
    const s = this.state || {}
    const p = s.player || {}
    const pos = [Number(p.x ?? 0), Number(p.y ?? 0), Number(p.z ?? 0)]
    const inv = {}
    for (const it of s.inventory || []) {
      const id = strip(it.item)
      if (id) inv[id] = (inv[id] || 0) + Number(it.count || 0)
    }
    const entities = (s.entities || []).map((e) => {
      const name = strip(e.type)
      return {
        id: e.id,
        type: e.type,
        name,
        pos: [e.x, e.y, e.z],
        dist: Number(e.dist ?? 999),
        isPlayer: false,
        category: HOSTILE.includes(name) ? 'hostile' : ANIMAL.includes(name) ? 'animal' : 'mob',
      }
    })
    for (const pl of s.players || []) {
      entities.push({
        id: 'player:' + pl.name,
        type: 'player',
        name: pl.name,
        pos: [pl.x, pl.y, pl.z],
        dist: Number(pl.dist ?? 999),
        isPlayer: true,
        category: 'player',
      })
    }
    const chat = (s.chat || []).slice(-20).map((c) => {
      const text = String(c.text || '')
      const m = text.match(/^<([^>]+)>\s*(.*)$/)
      return { from: m ? m[1] : 'chat', text: m ? m[2] : text, t: Number(c.at || Date.now()) }
    })
    const dayTime = Number(s.dayTime ?? 0)
    const isNight = dayTime >= 13000 && dayTime < 23000
    const below = strip(s.blocks?.below || 'air')
    return {
      body: 'client-mod',
      self: {
        name: p.name || 'Sakura',
        hp: Number(p.health ?? 0),
        food: Number(p.food ?? 0),
        pos,
        onGround: Boolean(p.onGround),
        inWater: Boolean(p.inWater),
        below,
        light: Number(s.blocks?.light ?? -1),
      },
      world: {
        dayTime,
        isNight,
        dimension: s.dimension,
        light: Number(s.blocks?.light ?? -1),
      },
      inventory: inv,
      entities,
      chat,
      capabilities: this.capabilities,
      alive: this.alive,
      raw: { menu: s.menu, mineJob: s.mineJob, tools: s.toolInfo },
    }
  }

  async act(action, params = {}, requestId = null) {
    const rid = requestId || `client-${Date.now()}-${this.seq++}`
    const p = this.state?.player || {}
    const queue = (cmd) => {
      this.commands.push({ id: rid + '-' + this.commands.length, ...cmd })
    }
    try {
      switch (action) {
        case 'move_to':
          queue({ action: 'task', kind: 'goto', x: Math.round(params.x), y: Math.round(params.y ?? p.y), z: Math.round(params.z) })
          break
        case 'follow_entity':
          queue({ action: 'task', kind: 'follow', player: params.name || '' })
          break
        case 'stop':
          queue({ action: 'stop' })
          break
        case 'say':
          queue({ action: 'say', text: String(params.text ?? '') })
          break
        case 'look_at': {
          const dx = params.x - p.x
          const dy = (params.y ?? p.y) - (p.y + 1.62)
          const dz = params.z - p.z
          const yaw = Math.atan2(-dx, dz) * 180 / Math.PI
          const pitch = -Math.atan2(dy, Math.hypot(dx, dz)) * 180 / Math.PI
          queue({ action: 'look', yaw, pitch })
          break
        }
        case 'jump':
          queue({ action: 'jump' })
          break
        case 'flee': {
          const from = params.from || [p.x - 1, p.z - 1]
          const dx = p.x - from[0]
          const dz = p.z - from[1]
          const len = Math.hypot(dx, dz) || 1
          const d = params.distance ?? 10
          queue({ action: 'task', kind: 'goto', x: Math.round(p.x + dx / len * d), y: Math.round(p.y), z: Math.round(p.z + dz / len * d) })
          break
        }
        case 'attack_entity':
          queue({ action: 'attack', radius: 6 })
          break
        case 'hunt':
          queue({ action: 'attack', radius: 16 })
          break
        case 'gather': {
          const block = strip(params.block || 'log')
          queue({ action: 'digNearest', block, count: 1 })
          break
        }
        case 'break_block':
          // 旧协议没有精确坐标破坏；退化为按类型挖最近（由模组自己的 A* 执行）
          queue({ action: 'digNearest', block: strip(params.block || 'air'), count: 1 })
          break
        case 'place_block':
          return makeResult(rid, { ok: false, error: 'unsupported', evidence: { action } })
        case 'eat': {
          const slot = (this.state?.inventory || []).find((it) => FOOD.includes(strip(it.item)))?.slot
          if (slot == null) return makeResult(rid, { ok: false, error: 'item_not_found' })
          queue({ action: 'selectSlot', slot: Math.max(0, Math.min(8, slot)) })
          queue({ action: 'useItem' })
          break
        }
        case 'wait':
        case 'sleep':
          break
        default:
          return makeResult(rid, { ok: false, error: 'unsupported', evidence: { action } })
      }
      return makeResult(rid, { ok: true, effect: 'observed' })
    } catch (e) {
      return makeResult(rid, { ok: false, error: e?.message || String(e) })
    }
  }
}
