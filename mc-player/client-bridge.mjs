/**
 * client-bridge.mjs — 和「真实客户端里的 mod」通信的接收端（L0 的第二种后端）。
 *
 * 方向：mod 主动 POST /dshmc/state，我们在**同一个响应**里回 { commands: [...] }。
 * 这样两端都不需要 WebSocket 帧解析，也不需要重连状态机。
 *
 * 为什么要有这个后端：mineflayer 是原版协议客户端，看不懂 mod 服务端的自定义封包，
 * 也点不了服务器弹的自定义 GUI（比如铁砧注册）。mod 跑在真实客户端里，看到的就是玩家看到的。
 */

import http from 'node:http'

const MAX_BODY = 2 * 1024 * 1024
const DEFAULT_TIMEOUT = 3000

export class ClientBridge {
  /**
   * @param {object} o
   * @param {number} o.port       监听端口（默认 18765）
   * @param {string} o.username   只认这个玩家的客户端（默认 Sakura）
   * @param {Function} o.emit     日志
   */
  constructor({ port = 18765, username = 'Sakura', emit = () => {} } = {}) {
    this.port = port
    this.username = username
    this.emit = emit
    this.server = null
    /** 每个客户端一份状态：玩家名 → { state, at } */
    this.clients = new Map()
    /** 兼容旧字段：指向"首选客户端"的状态 */
    this.latest = null
    this.latestAt = 0
    /** 已下发、还没回结果的命令：id → { resolve, reject, timer, at } */
    this.pending = new Map()
    /** 等下一次 POST 时带走的命令队列 */
    this.queue = []
    this.seq = 0
    this.stats = { posts: 0, lastPostAt: 0, errors: 0, ignored: 0 }
  }

  /** 首选客户端（我们自己的那个）的最近上报时间 */
  get latestAtPreferred() {
    const rec = this.clients.get(this.username)
    return rec ? rec.at : 0
  }

  get connected() {
    // 🔴 别用"3 秒内有上报"当连接判据。
    //    mod 空闲时不一定频繁上报 → 判定断开 → 决策机不动 → 更没变化 → 死锁。
    //    实测：插件重载后 mc_brain on 一直报 backend:"none"，
    //    但 mc_client ping 是通的 —— 客户端明明活着。
    //    现在按"最近一分钟内收到过上报"算在线（心跳级），超时才认为断了。
    if (this.stats.posts > 0 && Date.now() - this.stats.lastPostAt < 60000) return true
    return Boolean(this.latestAtPreferred) && Date.now() - this.latestAtPreferred < 3000
  }

  get ageMs() {
    const t = this.latestAtPreferred
    return t ? Date.now() - t : -1
  }

  start() {
    if (this.server) return this.server
    this.server = http.createServer((req, res) => this.#handle(req, res))
    this.server.on('error', (err) => {
      this.stats.errors += 1
      this.emit('warn', `客户端桥监听失败（${this.port}）：${err.message}`)
    })
    this.server.listen(this.port, '127.0.0.1', () => {
      this.emit('info', `客户端桥已监听 http://127.0.0.1:${this.port}/dshmc/state`)
    })
    return this.server
  }

  stop() {
    if (!this.server) return
    try {
      this.server.close()
    } catch {
      /* ignore */
    }
    this.server = null
    for (const [, p] of this.pending) {
      clearTimeout(p.timer)
      p.reject(new Error('桥已关闭'))
    }
    this.pending.clear()
  }

  /** 下发一条命令给**首选客户端**，等它执行完回报结果 */
  call(action, params = {}, timeoutMs = DEFAULT_TIMEOUT) {
    const id = `c${++this.seq}`
    const cmd = { id, action, for: this.username, ...params }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        // 超时的命令必须从队列里摘掉。否则客户端下次连上来会把它再执行一遍，
        // 一个两秒前就已经失败的动作在几小时后被"补做"是更糟的结果。
        const at = this.queue.indexOf(cmd)
        if (at >= 0) this.queue.splice(at, 1)
        reject(new Error(`客户端 ${timeoutMs}ms 内没有回报（${action}）`))
      }, timeoutMs)
      this.pending.set(id, { resolve, reject, timer, at: Date.now() })
      this.queue.push(cmd)
    })
  }

  /** 快照：给工具和面板直接读，不产生命令开销 */
  snapshot() {
    const rec = this.clients.get(this.username)
    return {
      connected: this.connected,
      ageMs: this.ageMs,
      username: this.username,
      stats: this.stats,
      // 所有在线客户端（含别人的），方便排查"为什么状态在跳"
      clients: [...this.clients.entries()].map(([name, r]) => ({
        name,
        ageMs: Date.now() - r.at,
        inWorld: Boolean(r.state && r.state.inWorld),
      })),
      state: rec ? rec.state : null,
    }
  }

  /** 内部：从一次上报里取出玩家名 */
  static nameOf(payload) {
    const p = payload && payload.player
    if (p && p.name) return String(p.name)
    return '(不在世界)'
  }

  /* ---------------------------------------------------------------- 内部 --- */

  #handle(req, res) {
    const url = String(req.url || '')
    const path = url.split('?')[0]

    if (req.method === 'GET' && path === '/dshmc/latest') {
      return this.#json(res, 200, this.snapshot())
    }

    if (req.method !== 'POST' || path !== '/dshmc/state') {
      return this.#json(res, 404, { ok: false, error: 'not found' })
    }

    let size = 0
    const chunks = []
    req.on('data', (c) => {
      size += c.length
      if (size > MAX_BODY) {
        req.destroy()
        return
      }
      chunks.push(c)
    })
    req.on('end', () => {
      let payload
      try {
        payload = JSON.parse(Buffer.concat(chunks).toString('utf8'))
      } catch {
        this.stats.errors += 1
        return this.#json(res, 400, { ok: false, error: 'bad json' })
      }

      this.stats.posts += 1
      this.stats.lastPostAt = Date.now()

      // 按玩家名分别记账：两个客户端同时上报时不会互相覆盖
      const who = ClientBridge.nameOf(payload)
      this.clients.set(who, { state: payload, at: Date.now() })
      if (who === this.username) {
        this.latest = payload
        this.latestAt = Date.now()
      } else {
        this.stats.ignored += 1
      }

      // 消化执行结果
      if (Array.isArray(payload.results)) {
        for (const r of payload.results) {
          const p = r && r.id ? this.pending.get(r.id) : null
          if (!p) continue
          clearTimeout(p.timer)
          this.pending.delete(r.id)
          p.resolve(r)
        }
      }

      // 只把**发给这个客户端**的命令带走，别人的命令留在队列里
      const mine = []
      const rest = []
      for (const c of this.queue) {
        if (!c.for || c.for === who) mine.push(c)
        else rest.push(c)
      }
      this.queue = rest
      return this.#json(res, 200, { ok: true, you: who, commands: mine.slice(0, 32) })
    })
  }

  #json(res, code, obj) {
    try {
      const body = JSON.stringify(obj)
      res.statusCode = code
      res.setHeader('Content-Type', 'application/json; charset=utf-8')
      res.setHeader('Cache-Control', 'no-store')
      res.end(body)
    } catch {
      try {
        res.statusCode = 500
        res.end('{}')
      } catch {
        /* ignore */
      }
    }
  }
}
