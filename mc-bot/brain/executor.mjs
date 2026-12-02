/**
 * 决策执行器：Body Contract → Mineflayer 身体。
 *
 * 对应 Java `BrainRunner` 的最小可执行路径：反射/跟随/目标 → 动作。
 * 不含聊天 LLM；被点名时先用模板回一句（SakuraLite 的同一套语气）。
 */
import { buildFeature, isHostile } from './feature.mjs'
import { decide } from './decide.mjs'

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function nearestHostile(obs) {
  return (obs.entities || [])
    .filter((e) => !e.isPlayer && isHostile(e))
    .sort((a, b) => a.dist - b.dist)[0] || null
}

export class SakuraBrain {
  constructor({ body, home = { x: 0, z: 0 }, log = console.log, now = Date.now, intervalMs = 2000 } = {}) {
    this.body = body
    this.home = home
    this.log = log
    this.now = now
    this.intervalMs = intervalMs
    this.timer = null
    this.busy = false
    this.currentGoal = null
    this.goalSince = 0
    this.idleSince = 0
    this.failed = {}
    this.lastChatAt = 0
    this.lastSpokeAt = 0
    this.lastDecision = null
  }

  start() {
    this.timer = setInterval(() => {
      this.tick().catch((e) => this.log('brain tick error:', e.message))
    }, this.intervalMs)
  }

  stop() {
    if (this.timer) clearInterval(this.timer)
    this.timer = null
  }

  status() {
    return {
      goal: this.currentGoal,
      since: this.goalSince,
      idleSecs: Math.floor((this.now() - this.idleSince) / 1000),
      last: this.lastDecision,
    }
  }

  async tick() {
    if (this.busy) return
    this.busy = true
    try {
      const obs = this.body.observe()
      if (!obs.alive) return
      const nowMs = this.now()
      const idleSecs = this.currentGoal === 'idle'
        ? (nowMs - (this.idleSince || nowMs)) / 1000
        : 0
      const f = buildFeature(obs, { home: this.home, idleSecs, failed: this.failed })

      await this.maybeReply(obs)
      const d = decide(f, {
        currentGoal: this.currentGoal,
        goalSince: this.goalSince,
        now: nowMs,
        minCommitMs: 4000,
        idleSecs,
        home: this.home,
        dayTime: obs.world?.dayTime,
        blocked: new Set(Object.keys(this.failed).filter((g) => (this.failed[g] || 0) >= 3)),
      })
      this.lastDecision = d
      if (d.goal !== this.currentGoal) {
        this.currentGoal = d.goal
        this.goalSince = nowMs
        this.idleSince = nowMs
      }
      if (d.goal === 'idle' && !this.idleSince) this.idleSince = nowMs
      if (d.goal !== 'idle') this.idleSince = nowMs

      const action = d.action || this.goalAction(d.goal, obs, f)
      if (!action) return
      const res = await this.run(action, obs)
      if (res && res.ok === false) {
        this.failed[d.goal] = (this.failed[d.goal] || 0) + 1
      } else if (this.failed[d.goal]) {
        this.failed[d.goal] = Math.max(0, this.failed[d.goal] - 1)
      }
    } finally {
      this.busy = false
    }
  }

  async maybeReply(obs) {
    const last = (obs.chat || [])[obs.chat.length - 1]
    if (!last || last.t <= this.lastChatAt) return
    this.lastChatAt = last.t
    if (!/sakura|樱/i.test(String(last.text || ''))) return
    if (Date.now() - this.lastSpokeAt < 5000) return
    this.lastSpokeAt = Date.now()
    const reply = /你好|hello|hi/i.test(last.text) ? '你好呀，我在。'
      : /在吗/.test(last.text) ? '在的。'
        : /名字|你是谁/.test(last.text) ? '我是 Sakura。'
          : '嗯，我听到了。'
    await this.body.act('say', { text: reply })
    this.log('reply ->', last.from + ':', reply)
  }

  goalAction(goal, obs, f) {
    const self = obs.self.pos
    switch (goal) {
      case 'survive': {
        const h = nearestHostile(obs)
        if (!h) return { type: 'wait', seconds: 1 }
        if (f.hp <= 10 || (f.hp < 14 && h.dist < 6)) {
          return { type: 'flee', from: [h.pos[0], h.pos[2]], distance: 10 }
        }
        return { type: 'attack', id: h.id, name: h.name }
      }
      case 'gather_wood':
        return { type: 'gather', block: 'log' }
      case 'get_food':
        return { type: 'hunt' }
      case 'return_home':
        return { type: 'move', x: this.home.x, y: self[1], z: this.home.z, tolerance: 2 }
      case 'follow_player':
        return f.playerName ? { type: 'follow', name: f.playerName, distance: 3 } : null
      case 'shelter':
        if (f.baseDist > 24) return { type: 'move', x: this.home.x, y: self[1], z: this.home.z, tolerance: 2 }
        if (f.playerName && f.playerDist < 24) return { type: 'follow', name: f.playerName, distance: 3 }
        return { type: 'wait', seconds: 2 }
      case 'idle':
      default: {
        if (f.idleSecs < 8) return { type: 'wait', seconds: 2 }
        const x = self[0] + (Math.random() * 10 - 5)
        const z = self[2] + (Math.random() * 10 - 5)
        return { type: 'move', x, y: self[1], z, tolerance: 2 }
      }
    }
  }

  async run(a, obs) {
    switch (a.type) {
      case 'stop': return this.body.act('stop')
      case 'jump': return this.body.act('jump')
      case 'eat': return this.body.act('eat')
      case 'hunt': return this.body.act('hunt')
      case 'flee': return this.body.act('flee', { from: a.from, distance: a.distance ?? 10 })
      case 'follow': return this.body.act('follow_entity', { name: a.name, distance: a.distance ?? 3 })
      case 'attack':
        return this.body.act('attack_entity', a.id != null ? { id: a.id } : { name: a.name })
      case 'gather': return this.body.act('gather', { block: a.block || 'log' })
      case 'move': return this.body.act('move_to', { x: a.x, y: a.y, z: a.z, tolerance: a.tolerance ?? 2 })
      case 'goto_home':
        return this.body.act('move_to', { x: this.home.x, y: obs.self.pos[1], z: this.home.z, tolerance: 2 })
      case 'wait':
      default:
        return this.body.act('wait', { seconds: a.seconds ?? 2 })
    }
  }
}
