/**
 * yggdrasil.mjs — 第三方登录（LittleSkin / Yggdrasil）多账号管理。
 *
 * 用户口径：第三方验证就是 LittleSkin 这类 Yggdrasil 协议，不是观察者/录像。
 *
 * 用法：
 *   # 登录（密码可用 YGGDRASIL_PASSWORD 环境变量，避免进 shell history）
 *   node tools/yggdrasil.mjs login --name sakura2 --username <邮箱/用户名> --api https://littleskin.cn/api/yggdrasil
 *   node tools/yggdrasil.mjs list
 *   node tools/yggdrasil.mjs refresh --name sakura2
 *   node tools/yggdrasil.mjs validate --name sakura2
 *
 * 账号文件：.data/yggdrasil/accounts.json（gitignored；含 accessToken，不要提交）
 * 启动器：node tools/launch-client.mjs --account sakura2 --bat "F:\SAK\...bat" --server host:port
 *   （authlib-injector 的 -javaagent 由 --bat 继承；账号 token 覆盖 bat 里的）
 */
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const FILE = path.join(ROOT, '.data', 'yggdrasil', 'accounts.json')
const DEFAULT_API = 'https://littleskin.cn/api/yggdrasil'

function arg(name, fallback = null) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}
const CMD = process.argv[2] || 'list'
const NAME = String(arg('name', 'default'))
const API = String(arg('api', DEFAULT_API)).replace(/\/$/, '')
const log = (...a) => console.log('[yggdrasil]', ...a)

function load() {
  try { return JSON.parse(fs.readFileSync(FILE, 'utf8')) } catch { return { accounts: {} } }
}
function save(all) {
  fs.mkdirSync(path.dirname(FILE), { recursive: true })
  fs.writeFileSync(FILE, JSON.stringify(all, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 })
}
function mask(t) {
  const s = String(t || '')
  return s.length <= 8 ? '***' : s.slice(0, 4) + '…' + s.slice(-4)
}

async function post(url, body) {
  const r = await fetch(url, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify(body),
  })
  const text = await r.text()
  let data = null
  try { data = JSON.parse(text) } catch {}
  if (!r.ok) {
    const msg = data?.errorMessage || data?.error || text.slice(0, 200)
    throw new Error(`HTTP ${r.status}: ${msg}`)
  }
  return data
}

async function login() {
  const username = String(arg('username', ''))
  let password = String(arg('password', process.env.YGGDRASIL_PASSWORD || ''))
  if (!username || !password) throw new Error('login 需要 --username 和密码（--password 或 YGGDRASIL_PASSWORD）')
  const clientToken = String(arg('client-token', crypto.randomUUID()))
  const data = await post(`${API}/authserver/authenticate`, {
    agent: { name: 'Minecraft', version: 1 },
    username,
    password,
    clientToken,
    requestUser: false,
  })
  const profile = data.selectedProfile
  if (!profile) throw new Error('服务器没有返回 selectedProfile')
  const all = load()
  all.accounts[NAME] = {
    api: API,
    accessToken: data.accessToken,
    clientToken: data.clientToken || clientToken,
    selectedProfile: profile,
    availableProfiles: data.availableProfiles || [profile],
    obtainedAt: new Date().toISOString(),
  }
  save(all)
  log(`已保存账号 ${NAME}: ${profile.name} (${profile.id}) token=${mask(data.accessToken)}`)
}

async function refresh() {
  const all = load()
  const a = all.accounts[NAME]
  if (!a) throw new Error('没有这个账号：' + NAME)
  const data = await post(`${a.api}/authserver/refresh`, {
    accessToken: a.accessToken, clientToken: a.clientToken, requestUser: false,
  })
  a.accessToken = data.accessToken
  a.clientToken = data.clientToken || a.clientToken
  if (data.selectedProfile) a.selectedProfile = data.selectedProfile
  a.obtainedAt = new Date().toISOString()
  save(all)
  log(`已刷新 ${NAME}: ${a.selectedProfile?.name} token=${mask(a.accessToken)}`)
}

async function validate() {
  const all = load()
  const a = all.accounts[NAME]
  if (!a) throw new Error('没有这个账号：' + NAME)
  const r = await fetch(`${a.api}/authserver/validate`, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ accessToken: a.accessToken, clientToken: a.clientToken }),
  })
  log(`${NAME}: ${r.ok ? '有效' : '无效/过期（跑 refresh）'}`)
}

function list() {
  const all = load()
  const names = Object.keys(all.accounts || {})
  if (!names.length) { log('还没有账号；先 login'); return }
  for (const n of names) {
    const a = all.accounts[n]
    log(`${n} | ${a.selectedProfile?.name || '?'} | ${a.selectedProfile?.id || '?'} | token=${mask(a.accessToken)} | ${a.obtainedAt || ''}`)
  }
}

try {
  if (CMD === 'login') await login()
  else if (CMD === 'refresh') await refresh()
  else if (CMD === 'validate') await validate()
  else if (CMD === 'list') list()
  else { console.error('用法：login|refresh|validate|list'); process.exit(2) }
  process.exit(0)
} catch (e) {
  console.error('[yggdrasil] ❌', e.message)
  process.exit(1)
}
