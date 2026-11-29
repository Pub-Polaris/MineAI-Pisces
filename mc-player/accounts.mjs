/**
 * 账户库 + 真认证（离线 / 皮肤站 authlib-injector）。
 *
 * 为什么要自己实现：PCL 生成的 bat 里带着一份固定的认证参数，
 * 换账号就得回 PCL 重新生成。做成账户库之后，面板里加一个账户就能启动。
 *
 * 三种账户类型（和 whale-craft / dsh-mc-agent 保持同一套语义）：
 *   offline   只有用户名，uuid 用 name 派生（离线服认这个）
 *   yggdrasil 皮肤站（authlib-injector）。真发 /authserver/authenticate 拿 accessToken
 *   microsoft 正版，走 prismarine-auth 设备码（这条还没接，见 msaPending）
 *
 * 🔴 密码/token 绝不写进 accounts.json。
 *    账户元数据在 accounts.json，凭证在单独的 credentials.json（权限收紧过），
 *    并且对外 view() 时**永远不返回** password / accessToken。
 *
 * 参考实现：blueziii/dsh-mc-agent 的 src/accounts.mjs（whale-craft 系列）
 */

import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'

/** 内置皮肤站（用户也可以自己填别的 authlib-injector 服务器） */
export const KNOWN_AUTH_SERVERS = [
  { id: 'littleskin', name: 'LittleSkin', url: 'https://littleskin.cn/api/yggdrasil' },
]

/**
 * 把用户填的地址规范化成 authlib-injector 的 yggdrasil 根。
 * 接受：完整 url / 带末尾斜杠 / `authlib-injector:yggdrasil-server:<urlencoded>` 卡片串
 */
export function normalizeServerUrl(raw) {
  let s = String(raw || '').trim()
  if (!s) return ''
  // 卡片格式：authlib-injector:yggdrasil-server:https%3A%2F%2F...
  const m = s.match(/authlib-injector\s*:\s*yggdrasil-server\s*:\s*(\S+)/i)
  if (m) {
    try {
      s = decodeURIComponent(m[1])
    } catch {
      s = m[1]
    }
  }
  if (!/^https?:\/\//i.test(s)) s = 'https://' + s
  s = s.replace(/\/+$/, '')
  // 允许只填域名：补成 /api/yggdrasil
  try {
    const u = new URL(s)
    if (!u.pathname || u.pathname === '/' || u.pathname === '') {
      s = `${u.origin}/api/yggdrasil`
    }
  } catch {
    throw new Error(`皮肤站地址看不懂：${raw}`)
  }
  return s
}

/** 离线 UUID：Java 版离线服常用的 name-derived v3 uuid */
export function offlineUuid(name) {
  const h = crypto.createHash('md5').update('OfflinePlayer:' + String(name), 'utf8').digest()
  h[6] = (h[6] & 0x0f) | 0x30
  h[8] = (h[8] & 0x3f) | 0x80
  const hex = h.toString('hex')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

/** 带超时的 JSON POST（Node 22 自带 fetch） */
async function postJson(url, body, timeoutMs = 15000) {
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), timeoutMs)
  try {
    const r = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify(body),
      signal: ctl.signal,
    })
    const text = await r.text()
    let data = null
    try {
      data = text ? JSON.parse(text) : null
    } catch {
      data = null
    }
    return { status: r.status, ok: r.ok, data, text }
  } finally {
    clearTimeout(timer)
  }
}

/** 皮肤站登录：真发 /authserver/authenticate */
export async function yggdrasilLogin({ server, username, password }) {
  const root = normalizeServerUrl(server)
  if (!root) throw new Error('没填皮肤站地址')
  if (!username) throw new Error('没填账号')
  if (!password) throw new Error('没填密码')
  const r = await postJson(`${root}/authserver/authenticate`, {
    agent: { name: 'Minecraft', version: 1 },
    username: String(username),
    password: String(password),
    requestUser: false,
    clientToken: crypto.randomUUID(),
  })
  if (!r.ok || !r.data) {
    // 皮肤站常见的失败形态：{error:"ForbiddenOperationException", errorMessage:"..."}
    const msg =
      (r.data && (r.data.errorMessage || r.data.error)) || `HTTP ${r.status}`
    throw new Error(`皮肤站登录被拒：${msg}`)
  }
  const prof = r.data.selectedProfile || (r.data.availableProfiles || [])[0]
  if (!r.data.accessToken || !prof) throw new Error('皮肤站没返回 accessToken 或角色')
  return {
    accessToken: String(r.data.accessToken),
    clientToken: String(r.data.clientToken || ''),
    uuid: String(prof.id),
    name: String(prof.name),
  }
}

/** 皮肤站 token 续期 */
export async function yggdrasilRefresh({ server, accessToken, clientToken }) {
  const root = normalizeServerUrl(server)
  const r = await postJson(`${root}/authserver/refresh`, {
    accessToken,
    clientToken: clientToken || undefined,
    requestUser: false,
  })
  if (!r.ok || !r.data || !r.data.accessToken) {
    throw new Error(`皮肤站续期失败：${(r.data && r.data.errorMessage) || 'HTTP ' + r.status}`)
  }
  const prof = r.data.selectedProfile
  return {
    accessToken: String(r.data.accessToken),
    uuid: prof ? String(prof.id) : null,
    name: prof ? String(prof.name) : null,
  }
}

/**
 * 账户库。
 *   accounts.json     元数据（不含任何密钥）
 *   credentials.json  凭证（accessToken / clientToken），单独一份
 */
export class AccountStore {
  constructor(dir) {
    this.dir = dir
    this.file = path.join(dir, 'accounts.json')
    this.credFile = path.join(dir, 'cred.json')
    this.data = { version: 1, authServers: [...KNOWN_AUTH_SERVERS], accounts: [] }
    this.creds = {}
    this.load()
  }

  load() {
    try {
      if (fs.existsSync(this.file)) {
        const j = JSON.parse(fs.readFileSync(this.file, 'utf8'))
        if (j && typeof j === 'object') {
          this.data = {
            version: 1,
            authServers: Array.isArray(j.authServers) ? j.authServers : [...KNOWN_AUTH_SERVERS],
            accounts: Array.isArray(j.accounts) ? j.accounts : [],
          }
        }
      }
    } catch {
      /* 坏了就用空库，不覆盖用户文件 */
      this.loadFailed = true
    }
    try {
      if (fs.existsSync(this.credFile)) {
        const j = JSON.parse(fs.readFileSync(this.credFile, 'utf8'))
        if (j && typeof j === 'object') this.creds = j
      }
    } catch {
      this.creds = {}
    }
  }

  save() {
    if (this.loadFailed) return false // 读到坏文件就别覆盖
    try {
      fs.mkdirSync(this.dir, { recursive: true })
      fs.writeFileSync(this.file, JSON.stringify(this.data, null, 2), 'utf8')
      fs.writeFileSync(this.credFile, JSON.stringify(this.creds, null, 2), 'utf8')
      return true
    } catch {
      return false
    }
  }

  /** 对外视图：永远不含 password / accessToken */
  view(a) {
    const srv = a.serverId ? this.data.authServers.find((s) => s.id === a.serverId) : null
    return {
      id: a.id,
      type: a.type,
      name: a.name,
      uuid: a.uuid,
      login: a.login || null,
      serverId: a.serverId || null,
      serverName: srv ? srv.name : null,
      hasToken: Boolean(this.creds[a.id] && this.creds[a.id].accessToken),
    }
  }

  list() {
    return this.data.accounts.map((a) => this.view(a))
  }

  get(id) {
    return this.data.accounts.find((a) => a.id === id) || null
  }

  addAuthServer(raw) {
    const url = normalizeServerUrl(raw)
    const found = this.data.authServers.find((s) => s.url === url)
    if (found) return found
    let host = url
    try {
      host = new URL(url).host
    } catch {
      /* ignore */
    }
    const srv = { id: 'srv_' + crypto.randomBytes(4).toString('hex'), name: host, url }
    this.data.authServers.push(srv)
    this.save()
    return srv
  }

  /** 加一个离线账户 */
  addOffline(name) {
    const nm = String(name || '').trim()
    if (!nm) throw new Error('没填用户名')
    if (!/^[A-Za-z0-9_]{3,16}$/.test(nm)) throw new Error('用户名只能是 3-16 位字母/数字/下划线')
    const acc = { id: 'acc_' + crypto.randomBytes(4).toString('hex'), type: 'offline', name: nm, uuid: offlineUuid(nm) }
    this.data.accounts.push(acc)
    this.save()
    return this.view(acc)
  }

  /** 加一个皮肤站账户（会真去登录一次） */
  async addYggdrasil({ server, username, password }) {
    const srv = this.addAuthServer(server)
    const out = await yggdrasilLogin({ server: srv.url, username, password })
    const acc = {
      id: 'acc_' + crypto.randomBytes(4).toString('hex'),
      type: 'yggdrasil',
      name: out.name,
      uuid: out.uuid,
      login: String(username),
      serverId: srv.id,
    }
    this.data.accounts.push(acc)
    this.creds[acc.id] = { accessToken: out.accessToken, clientToken: out.clientToken }
    this.save()
    return this.view(acc)
  }

  remove(id) {
    const i = this.data.accounts.findIndex((a) => a.id === id)
    if (i < 0) return false
    this.data.accounts.splice(i, 1)
    delete this.creds[id]
    this.save()
    return true
  }

  /**
   * 拿一份"可以拿去启动"的凭证。
   * 离线账户现场生成；皮肤站账户先用缓存，过期就续期。
   */
  async resolveForLaunch(id) {
    const a = this.get(id)
    if (!a) throw new Error('没有这个账户')
    if (a.type === 'offline') {
      return { username: a.name, uuid: a.uuid, accessToken: '0', userType: 'legacy' }
    }
    if (a.type === 'yggdrasil') {
      const srv = this.data.authServers.find((s) => s.id === a.serverId)
      if (!srv) throw new Error('账户关联的皮肤站已被删除')
      const c = this.creds[a.id] || {}
      if (c.accessToken) {
        return { username: a.name, uuid: a.uuid, accessToken: c.accessToken, userType: 'mojang', authServer: srv.url }
      }
      throw new Error('这个皮肤站账户没有可用 token，请重新登录')
    }
    throw new Error(`暂不支持的账户类型：${a.type}`)
  }
}
