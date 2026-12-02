/**
 * selfhost.mjs — M6.1 S 模式：用自己的 vanilla 服务端 + 本地存档跑一个可加入的世界。
 *
 * 为什么独立于 testserver.mjs：
 *   testserver 是 NeoForge + dshmc 的 e2e 专用；S 模式要能跑**没有本 mod 的 vanilla 世界**，
 *   并且以“玩家允许的本地存档”为输入。这里只做最小生命周期：复制世界 → 起服 → 等 RCON →
 *   打印加入地址 → 停止/备份。绝不碰 P:\MCS。
 *
 * 用法：
 *   node tools/selfhost.mjs start --world <存档目录或含 world/ 的目录> --name demo --port 25667 --eula
 *   node tools/selfhost.mjs status --name demo
 *   node tools/selfhost.mjs stop --name demo
 *   node tools/selfhost.mjs backup --name demo
 *   node tools/selfhost.mjs list
 *
 * 产物：.data/selfhost/<name>/（world、logs、rcon.txt、server.pid、backups/）
 */
import fs from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import { spawn, spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const BASE = path.join(ROOT, '.data', 'selfhost')
const JAVA = 'F:\\Program Files\\Java\\jdk-21.0.12\\bin\\java.exe'
const DEFAULT_JAR = 'P:\\MCS\\server.jar.vanilla-backup'

function arg(name, fallback = null) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}
const CMD = process.argv[2] || 'status'
const NAME = String(arg('name', 'demo'))
const DIR = path.join(BASE, NAME)
const PID_FILE = path.join(DIR, 'server.pid')
const PROPS = path.join(DIR, 'server.properties')
const LOG = path.join(DIR, 'logs', 'console.log')
const RCON_FILE = path.join(DIR, 'rcon.txt')
const BOT_PID_FILE = path.join(DIR, 'bot.pid')

const log = (...a) => console.log('[selfhost]', ...a)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function readProps() {
  const out = {}
  try {
    for (const line of fs.readFileSync(PROPS, 'utf8').split(/\r?\n/)) {
      if (!line || line.startsWith('#')) continue
      const i = line.indexOf('=')
      if (i > 0) out[line.slice(0, i).trim()] = line.slice(i + 1).trim()
    }
  } catch {}
  return out
}
const gamePort = () => Number(readProps()['server-port']) || 25667
const rconPort = () => Number(readProps()['rcon.port']) || 25677
const rconPass = () => {
  try { return fs.readFileSync(RCON_FILE, 'utf8').trim() } catch { return readProps()['rcon.password'] || '' }
}

function pid() {
  try { const n = Number(fs.readFileSync(PID_FILE, 'utf8').trim()); return n > 0 ? n : 0 } catch { return 0 }
}
function alive(p) {
  if (!p) return false
  try { process.kill(p, 0); return true } catch { return false }
}

/* ------------------------------------------------------------------ RCON --- */
function packet(id, type, body) {
  const b = Buffer.from(body, 'utf8')
  const p = Buffer.alloc(14 + b.length)
  p.writeInt32LE(10 + b.length, 0)
  p.writeInt32LE(id, 4)
  p.writeInt32LE(type, 8)
  b.copy(p, 12)
  p.writeInt16LE(0, 12 + b.length)
  return p
}

function rcon(command, timeoutMs = 5000) {
  const pass = rconPass()
  if (!pass) return Promise.reject(new Error('没有 RCON 密码'))
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host: '127.0.0.1', port: rconPort() })
    let buf = Buffer.alloc(0)
    let authed = false
    let out = ''
    const timer = setTimeout(() => { sock.destroy(); reject(new Error('RCON 超时')) }, timeoutMs)
    const done = (err, val) => { clearTimeout(timer); sock.destroy(); err ? reject(err) : resolve(val) }
    sock.on('error', (e) => done(e))
    sock.on('connect', () => sock.write(packet(1, 3, pass)))
    sock.on('data', (d) => {
      buf = Buffer.concat([buf, d])
      while (buf.length >= 4) {
        const len = buf.readInt32LE(0)
        if (buf.length < 4 + len) break
        const id = buf.readInt32LE(4)
        const type = buf.readInt32LE(8)
        const body = buf.subarray(12, 4 + len - 2).toString('utf8')
        buf = buf.subarray(4 + len)
        if (type === 2) {
          if (id === -1) return done(new Error('RCON 密码错误'))
          authed = true
          sock.write(packet(2, 2, command))
        } else if (type === 0) {
          out += body
          return done(null, out.trim())
        }
      }
    })
    sock.on('close', () => { if (!authed) done(new Error('RCON 连接被关闭')) })
  })
}

/* ----------------------------------------------------------------- 生命周期 --- */
function copyDir(src, dst) {
  fs.mkdirSync(dst, { recursive: true })
  for (const e of fs.readdirSync(src, { withFileTypes: true })) {
    if (e.name === 'session.lock') continue // 运行中的世界会锁这个文件
    const a = path.join(src, e.name)
    const b = path.join(dst, e.name)
    if (e.isDirectory()) copyDir(a, b)
    else fs.copyFileSync(a, b)
  }
}

function resolveWorld(src) {
  const p = path.resolve(src)
  if (!fs.existsSync(p)) throw new Error('世界目录不存在：' + p)
  if (fs.existsSync(path.join(p, 'level.dat'))) return p
  const nested = path.join(p, 'world')
  if (fs.existsSync(path.join(nested, 'level.dat'))) return nested
  throw new Error('找不到 level.dat（给存档目录或含 world/ 的游戏目录）：' + p)
}

function ensureJar(jar) {
  const src = path.resolve(String(jar || DEFAULT_JAR))
  if (!fs.existsSync(src)) throw new Error('找不到 vanilla 服务端 jar：' + src)
  fs.mkdirSync(DIR, { recursive: true })
  const dst = path.join(DIR, 'server.jar')
  if (!fs.existsSync(dst) || fs.statSync(dst).size !== fs.statSync(src).size) {
    log('复制服务端 jar →', dst)
    fs.copyFileSync(src, dst)
  }
  return dst
}

function writeProps(port) {
  const rcon = port + 10
  const pass = Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2)
  const lines = [
    'online-mode=false',
    `server-port=${port}`,
    'server-ip=127.0.0.1',
    'level-name=world',
    'generate-structures=true',
    'spawn-protection=0',
    'view-distance=6',
    'simulation-distance=6',
    'max-players=4',
    'motd=Sakura Selfhost',
    'enable-rcon=true',
    `rcon.port=${rcon}`,
    `rcon.password=${pass}`,
    'broadcast-rcon-to-ops=false',
    'allow-nether=false',
    'difficulty=peaceful',
    'gamemode=survival',
    'hardcore=false',
    'pvp=false',
    'spawn-monsters=false',
    'spawn-npcs=false',
    'spawn-animals=false',
    'enforce-secure-profile=false',
  ]
  fs.writeFileSync(PROPS, lines.join('\n') + '\n', 'utf8')
  fs.writeFileSync(path.join(DIR, 'eula.txt'), 'eula=true\n', 'utf8')
  fs.writeFileSync(RCON_FILE, pass + '\n', 'utf8')
  return { port, rconPort: rcon }
}

async function waitReady(timeoutMs = 90000) {
  const start = Date.now()
  while (Date.now() - start < timeoutMs) {
    if (!alive(pid())) throw new Error('服务端进程已退出（看 logs/console.log）')
    try {
      const out = await rcon('list', 1500)
      if (/players online|There are/.test(out)) return out
    } catch {}
    await sleep(500)
  }
  throw new Error('等待服务端就绪超时（看 logs/console.log）')
}

async function start() {
  const worldSrc = arg('world', null)
  if (!worldSrc) throw new Error('start 需要 --world <存档目录>')
  if (!arg('eula', false)) throw new Error('需要 --eula 表示你同意 Minecraft EULA（https://aka.ms/MinecraftEULA）')
  if (alive(pid())) throw new Error(`已有 selfhost 在跑（pid=${pid()}）；先 stop`)
  if (fs.existsSync(DIR) && arg('force', false)) fs.rmSync(DIR, { recursive: true, force: true })
  if (fs.existsSync(path.join(DIR, 'world')) && !arg('force', false)) {
    throw new Error(`目录已有 world：${DIR}；用 --force 重建或换 --name`)
  }
  fs.mkdirSync(path.join(DIR, 'logs'), { recursive: true })

  // 兼容两种输入：直接给 world/；或给游戏目录（含 world/）
  const src = resolveWorld(String(arg('world')))
  fs.rmSync(path.join(DIR, 'world'), { recursive: true, force: true })
  log('复制世界 →', path.join(DIR, 'world'))
  copyDir(src, path.join(DIR, 'world'))

  ensureJar(arg('jar', null))
  const port = Number(arg('port', 25667))
  writeProps(port)

  const out = fs.openSync(LOG, 'a')
  const child = spawn(JAVA, ['-Djava.net.preferIPv4Stack=true', '-Xms512M', '-Xmx1G',
    '-jar', 'server.jar', '--nogui'], {
    cwd: DIR, detached: true, windowsHide: true, stdio: ['ignore', out, out],
  })
  child.unref()
  fs.writeFileSync(PID_FILE, String(child.pid), 'utf8')
  log('启动 pid=' + child.pid + '，等待 RCON …')
  await waitReady()
  if (arg('bot', false)) {
    const botName = String(arg('bot-name', 'Sakura'))
    const out2 = fs.openSync(path.join(DIR, 'logs', 'bot.log'), 'a')
    const bot = spawn(process.execPath, [path.join(ROOT, 'mc-bot', 'main.mjs'),
      '--host', '127.0.0.1', '--port', String(port), '--username', botName], {
      cwd: path.join(ROOT, 'mc-bot'), detached: true, windowsHide: true,
      stdio: ['ignore', out2, out2],
    })
    bot.unref()
    fs.writeFileSync(BOT_PID_FILE, String(bot.pid), 'utf8')
    log('Sakura(bot) 启动 pid=' + bot.pid + '，日志 logs/bot.log')
  }
  log('READY 加入地址：localhost:' + port + '（服务器只绑 127.0.0.1）')
  log('备份：node tools/selfhost.mjs backup --name ' + NAME)
  log('停止：node tools/selfhost.mjs stop --name ' + NAME)
}

async function stop() {
  try {
    const bp = Number(fs.readFileSync(BOT_PID_FILE, 'utf8').trim())
    if (bp > 0) { try { process.kill(bp) } catch {} ; log('停止 bot pid=' + bp) }
    fs.rmSync(BOT_PID_FILE, { force: true })
  } catch {}
  const p = pid()
  if (!alive(p)) { log('未运行'); return }
  log('RCON stop pid=' + p)
  try { await rcon('stop', 5000) } catch (e) { log('RCON stop 失败：' + e.message) }
  const start = Date.now()
  while (Date.now() - start < 30000 && alive(p)) await sleep(500)
  if (alive(p)) {
    log('优雅停止超时，只终止本 PID ' + p)
    try { process.kill(p) } catch {}
  }
  try { fs.rmSync(PID_FILE, { force: true }) } catch {}
  log('已停止')
}

async function status() {
  const p = pid()
  if (!alive(p)) { log(`停止 | name=${NAME} | dir=${DIR}`); return }
  let botAlive = false
  try { botAlive = alive(Number(fs.readFileSync(BOT_PID_FILE, 'utf8').trim())) } catch {}
  let players = '?'
  try { players = await rcon('list', 2000) } catch (e) { players = 'RCON 未就绪: ' + e.message }
  log(`运行 | pid=${p} | game=${gamePort()} | rcon=${rconPort()} | bot=${botAlive ? 'on' : 'off'} | ${players}`)
}

function backup() {
  if (!fs.existsSync(path.join(DIR, 'world'))) throw new Error('没有 world 可备份')
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const dst = path.join(DIR, 'backups', stamp + '-world')
  fs.mkdirSync(path.dirname(dst), { recursive: true })
  log('备份 world →', dst)
  copyDir(path.join(DIR, 'world'), dst)
  const backups = fs.readdirSync(path.join(DIR, 'backups')).sort()
  for (const b of backups.slice(0, Math.max(0, backups.length - 3))) {
    fs.rmSync(path.join(DIR, 'backups', b), { recursive: true, force: true })
  }
  log('完成（保留最近 3 份）')
}

function list() {
  if (!fs.existsSync(BASE)) { log('还没有 selfhost 实例'); return }
  for (const name of fs.readdirSync(BASE).sort()) {
    const dir = path.join(BASE, name)
    let p = 0
    try { p = Number(fs.readFileSync(path.join(dir, 'server.pid'), 'utf8').trim()) } catch {}
    const props = (() => { try { return fs.readFileSync(path.join(dir, 'server.properties'), 'utf8') } catch { return '' } })()
    const port = (props.match(/^server-port=(.*)$/m) || [])[1] || '?'
    log(`${alive(p) ? '运行' : '停止'} | ${name} | port=${port} | ${dir}`)
  }
}

try {
  if (CMD === 'start') await start()
  else if (CMD === 'stop') await stop()
  else if (CMD === 'status') await status()
  else if (CMD === 'backup') backup()
  else if (CMD === 'list') list()
  else { console.error('用法：start|stop|status|backup|list'); process.exit(2) }
  process.exit(0)
} catch (e) {
  console.error('[selfhost] ❌', e.message)
  process.exit(1)
}
