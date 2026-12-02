/**
 * Mineflayer 身体适配器（M6.2a）
 *
 * 把 mineflayer 的 bot 包成 Body Contract 的"观察 + 动作"；不包含决策。
 */
import mineflayer from 'mineflayer'
import pathfinderPkg from 'mineflayer-pathfinder'
import { Vec3 } from 'vec3'
import { DEFAULT_CAPABILITIES, makeResult } from '../contract/body-contract.mjs'

const { pathfinder, Movements, goals } = pathfinderPkg

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

export class MineflayerBody {
  constructor(config = {}) {
    this.config = {
      host: '127.0.0.1',
      port: 25665,
      username: 'Sakura',
      version: '1.21.1',
      auth: 'offline',
      ...config,
    }
    this.bot = null
    this.chat = []
    this.capabilities = [...DEFAULT_CAPABILITIES]
    this.log = config.log || ((...a) => console.log('[body]', ...a))
  }

  async connect(timeoutMs = 20000) {
    const cfg = this.config
    const bot = mineflayer.createBot({
      host: cfg.host,
      port: cfg.port,
      username: cfg.username,
      auth: cfg.auth,
      version: cfg.version,
      hideErrors: true,
    })
    this.bot = bot
    bot.loadPlugin(pathfinder)

    bot.on('chat', (username, message) => {
      if (username === bot.username) return
      this.chat.push({ from: username, text: message, t: Date.now() })
      while (this.chat.length > 20) this.chat.shift()
    })
    bot.on('kicked', (reason) => this.log('kicked:', reason))
    bot.on('error', (err) => this.log('error:', err?.message || err))
    bot.on('end', (reason) => this.log('end:', reason))

    await new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('spawn timeout')), timeoutMs)
      bot.once('spawn', () => {
        clearTimeout(t)
        const moves = new Movements(bot)
        moves.canDig = true
        moves.allow1by1towers = false
        moves.scafoldingBlocks = []
        bot.pathfinder.setMovements(moves)
        resolve()
      })
      bot.once('error', (e) => {
        clearTimeout(t)
        reject(e)
      })
    })
    return this
  }

  async close() {
    try {
      this.bot?.quit('bye')
    } catch {}
    this.bot = null
  }

  get username() {
    return this.bot?.username
  }

  position() {
    const p = this.bot?.entity?.position
    return p ? [Math.floor(p.x), Math.floor(p.y), Math.floor(p.z)] : [0, 0, 0]
  }

  observe() {
    const bot = this.bot
    if (!bot?.entity) {
      return {
        body: 'mineflayer',
        self: { name: this.config.username, hp: 0, food: 0, pos: [0, 0, 0] },
        world: {}, inventory: {}, entities: [], chat: [], capabilities: this.capabilities,
        alive: false,
      }
    }
    const pos = bot.entity.position
    const entities = []
    for (const e of Object.values(bot.entities || {})) {
      if (e === bot.entity) continue
      const d = e.position.distanceTo(pos)
      if (d > 16) continue
      entities.push({
        id: e.id,
        type: e.type,
        name: e.username || e.name || e.displayName || String(e.type),
        pos: [e.position.x, e.position.y, e.position.z],
        dist: Number(d.toFixed(2)),
        isPlayer: Boolean(e.username),
      })
    }
    return {
      body: 'mineflayer',
      self: {
        name: bot.username,
        hp: bot.health,
        food: bot.food,
        pos: [pos.x, pos.y, pos.z],
        onGround: bot.entity.onGround,
        inWater: bot.entity.isInWater || false,
      },
      world: {
        dayTime: bot.time?.timeOfDay,
        isNight: bot.time?.isNight,
        dimension: bot.game?.dimension,
      },
      inventory: (bot.inventory?.items?.() || []).reduce((acc, it) => {
        if (it?.name) acc[it.name] = (acc[it.name] || 0) + it.count
        return acc
      }, {}),
      entities,
      chat: [...this.chat],
      capabilities: this.capabilities,
      alive: bot.health > 0,
    }
  }

  findPlayer(name) {
    if (!name) return null
    return Object.values(this.bot?.entities || {}).find(
      (e) => e.username && e.username.toLowerCase() === String(name).toLowerCase(),
    ) || null
  }

  /** 统一执行入口：返回 action_result */
  async act(action, params = {}, requestId = null) {
    const rid = requestId || `req-${Date.now()}`
    try {
      switch (action) {
        case 'move_to': {
          const goal = new goals.GoalNear(params.x, params.y, params.z, params.tolerance ?? 1)
          this.bot.pathfinder.setGoal(goal)
          const ok = await this.waitArrive(params.x, params.y, params.z, params.tolerance ?? 1.5, 30000)
          return makeResult(rid, { ok, effect: ok ? 'observed' : 'failed',
            error: ok ? null : 'not_arrived' })
        }
        case 'follow_entity': {
          const target = this.findPlayer(params.name)
          if (!target) return makeResult(rid, { ok: false, error: 'entity_not_found' })
          this.bot.pathfinder.setGoal(new goals.GoalFollow(target, params.distance ?? 3), true)
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'look_at': {
          await this.bot.lookAt(new Vec3(params.x, params.y, params.z), true)
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'attack_entity': {
          const target = this.findPlayer(params.name)
            || Object.values(this.bot.entities || {}).find((e) => String(e.id) === String(params.id))
          if (!target) return makeResult(rid, { ok: false, error: 'entity_not_found' })
          this.bot.attack(target)
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'break_block': {
          const block = this.bot.blockAt(new Vec3(params.x, params.y, params.z))
          if (!block || block.name === 'air') return makeResult(rid, { ok: false, error: 'block_air' })
          await this.bot.dig(block)
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'place_block': {
          const target = new Vec3(params.x, params.y, params.z)
          const below = this.bot.blockAt(target.offset(0, -1, 0))
          if (!below || below.name === 'air') return makeResult(rid, { ok: false, error: 'no_support' })
          const itemName = params.block || 'stone'
          const item = this.bot.inventory.items().find((i) => i.name === itemName)
          if (!item) return makeResult(rid, { ok: false, error: 'item_not_found' })
          await this.bot.equip(item, 'hand')
          await this.bot.placeBlock(below, new Vec3(0, 1, 0))
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'say': {
          this.bot.chat(String(params.text ?? ''))
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'wait': {
          await sleep(Math.max(0, Math.min(30000, (params.seconds ?? 1) * 1000)))
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        case 'stop': {
          this.bot.pathfinder.setGoal(null)
          return makeResult(rid, { ok: true, effect: 'observed' })
        }
        default:
          return makeResult(rid, { ok: false, error: 'unsupported', evidence: { action } })
      }
    } catch (e) {
      return makeResult(rid, { ok: false, error: e?.message || String(e) })
    }
  }

  async waitArrive(x, y, z, tolerance = 1.5, timeoutMs = 30000) {
    const start = Date.now()
    while (Date.now() - start < timeoutMs) {
      const p = this.position()
      const dx = p[0] + 0.5 - x
      const dz = p[2] + 0.5 - z
      const dy = p[1] - y
      if (Math.hypot(dx, dz) <= tolerance && Math.abs(dy) <= 2.5) return true
      await sleep(250)
    }
    return false
  }
}

