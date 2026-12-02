/**
 * Sakura-lite（M6.2a 原型行为）
 *
 * 只做最小闭环：观察 → 跟随最近玩家 / 被点名时回话 / 无事闲逛。
 * 不是完整 Sakura（完整决策仍在 mc-mod 的 Java 脑里）；这里先验证外部身体能"自己动、自己说"。
 */
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

export class SakuraLite {
  constructor({ body, log = console.log, name = 'Sakura' }) {
    this.body = body
    this.log = log
    this.name = name
    this.busy = false
    this.timer = null
    this.lastChatAt = 0
    this.lastSpokeAt = 0
    this.wanderAt = 0
  }

  start() {
    this.timer = setInterval(() => this.tick().catch((e) => this.log('tick error:', e.message)), 2000)
  }

  stop() {
    if (this.timer) clearInterval(this.timer)
    this.timer = null
  }

  async tick() {
    if (this.busy) return
    this.busy = true
    try {
      const o = this.body.observe()
      if (!o.alive) return
      const self = o.self.pos

      // 1) 被点名 → 回一句（冷却 5s）
      const last = o.chat[o.chat.length - 1]
      if (last && last.t > this.lastChatAt) {
        this.lastChatAt = last.t
        const text = String(last.text || '')
        if (/sakura|樱/i.test(text) && Date.now() - this.lastSpokeAt > 5000) {
          this.lastSpokeAt = Date.now()
          const reply = pickReply(text)
          await this.body.act('say', { text: reply })
          this.log('reply ->', last.from + ':', reply)
        }
      }

      // 2) 有玩家在附近 → 跟到 3 格内
      const player = o.entities
        .filter((e) => e.isPlayer)
        .sort((a, b) => a.dist - b.dist)[0]
      if (player) {
        if (player.dist > 4) {
          await this.body.act('follow_entity', { name: player.name, distance: 3 })
        }
        return
      }

      // 3) 没人 → 偶尔在原地附近走两步
      if (Date.now() > this.wanderAt) {
        this.wanderAt = Date.now() + 15000
        const x = self[0] + (Math.random() * 6 - 3)
        const z = self[2] + (Math.random() * 6 - 3)
        await this.body.act('move_to', { x, y: self[1], z, tolerance: 1.5 })
      }
    } finally {
      this.busy = false
    }
  }
}

function pickReply(text) {
  if (/你好|hello|hi/i.test(text)) return '你好呀，我在。'
  if (/在吗/.test(text)) return '在的。'
  if (/名字|你是谁/.test(text)) return '我是 Sakura。'
  return '嗯，我听到了。'
}
