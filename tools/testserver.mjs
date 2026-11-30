/**
 * testserver.mjs — 启/停/查/发命令给 headless 测试服（NeoForge 专用服）。
 *
 * 为什么单独一个脚本：
 *   · 客户端那套用窗口白名单杀进程（tools/stop-client.mjs），专用服没有窗口，
 *     必须靠 PID 文件 + RCON，**绝不能再批量杀 javaw**（AGENTS.md 里踩过两次）。
 *   · 无人值守时只能用 RCON 发指令；stdin 在脱离进程树后就没了。
 *
 * 用法：
 *   node tools/testserver.mjs start           # 启动并等到 RCON 就绪
 *   node tools/testserver.mjs stop            # RCON stop，超时再按 PID 杀
 *   node tools/testserver.mjs status          # 运行状态 + 端口
 *   node tools/testserver.mjs console "list"  # 发一条服务器指令
 *   node tools/testserver.mjs reset           # 停服并删掉测试世界（保留 mods/libraries）
 *   node tools/testserver.mjs start --dir P:\MC_DSH_SERVER
 */

import fs from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const JAVA = 'F:\\Program Files\\Java\\jdk-21.0.12\\bin\\java.exe'
const NF = '21.1.267'
const SERVER_PORT = 25666
const RCON_PORT = 25675

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const DIR = path.resolve(String(arg('dir', path.join(ROOT, '.data', 'testserver'))))
const PID_FILE = path.join(DIR, 'server.pid')
const CONSOLE_LOG = path.join(DIR, 'logs', 'console.log')
const RUN_BAT = path.join(DIR, 'run-server.bat')

/* 端口/RCON 以 <dir>/server.properties 为准（.data/testserver 与 P:\MCS 端口不同） */
function props() {
  const out = {}
  try {
    for (const line of fs.readFileSync(path.join(DIR, 'server.properties'), 'utf8').split(/\r?\n/)) {
      if (!line || line.startsWith('#')) continue
      const i = line.indexOf('=')
      if (i > 0) out[line.slice(0, i).trim()] = line.slice(i + 1).trim()
    }
  } catch {}
  return out
}
const gamePort = () => Number(props()['server-port']) || SERVER_PORT
const rconPort = () => Number(props()['rcon.port']) || RCON_PORT
const rconEnabled = () => String(props()['enable-rcon']).toLowerCase() === 'true'
function rconPassword() {
  try {
    return fs.readFileSync(path.join(DIR, 'rcon.txt'), 'utf8').trim()
  } catch {
    return props()['rcon.password'] || ''
  }
}

const log = (...a) => console.log('[testserver]', ...a)

/* ------------------------------------------------------------------ 进程 --- */

function readPid() {
  try {
    const pid = Number(fs.readFileSync(PID_FILE, 'utf8').trim())
    return pid > 0 ? pid : 0
  } catch {
    return 0
  }
}

function alive(pid) {
  if (!pid) return false
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

function javaPidsOfDir() {
  // 退化路径：PID 文件丢了时按命令行里的目录找，不按进程名批量杀
  const r = spawnSync(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-Command',
      `Get-CimInstance Win32_Process -Filter "name='java.exe' or name='javaw.exe'" | Where-Object { $_.CommandLine -like '*${DIR.replace(/'/g, "''")}*' } | Select-Object -ExpandProperty ProcessId`],
    { encoding: 'utf8', windowsHide: true },
  )
  return (r.stdout || '')
    .split(/\s+/)
    .map((s) => Number(s))
    .filter((n) => n > 0)
}

/* ------------------------------------------------------------------- RCON --- */

function rconPacket(id, type, body) {
  const b = Buffer.from(body, 'utf8')
  const p = Buffer.alloc(14 + b.length)
  p.writeInt32LE(10 + b.length, 0)
  p.writeInt32LE(id, 4)
  p.writeInt32LE(type, 8)
  b.copy(p, 12)
  p.writeInt16LE(0, 12 + b.length)
  return p
}

/** 发一条 RCON 命令，返回服务器回显（失败抛错） */
function rcon(command, timeoutMs = 5000) {
  const pass = rconPassword()
  if (!pass) throw new Error('没有 RCON 密码（rcon.txt / server.properties 都没有）')
  return new Promise((resolve, reject) => {
    const sock = net.connect({ host: '127.0.0.1', port: rconPort() })
    let buf = Buffer.alloc(0)
    let authed = false
    let out = ''
    const timer = setTimeout(() => {
      sock.destroy()
      reject(new Error('RCON 超时'))
    }, timeoutMs)
    const done = (err, val) => {
      clearTimeout(timer)
      sock.destroy()
      err ? reject(err) : resolve(val)
    }
    sock.on('error', (e) => done(e))
    sock.on('connect', () => sock.write(rconPacket(1, 3, pass)))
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
          sock.write(rconPacket(2, 2, command))
        } else if (type === 0) {
          out += body
          return done(null, out)
        }
      }
    })
    sock.on('close', () => {
      if (!authed) done(new Error('RCON 未认证'))
    })
  })
}

/* --------------------------------------------------------------- 启停逻辑 --- */

function buildRunBat() {
  const argsTxt = path.join(DIR, 'libraries', 'net', 'neoforged', 'neoforge', NF, 'win_args.txt')
  const flags = fs.existsSync(path.join(DIR, 'user_jvm_args.txt')) ? '@user_jvm_args.txt ' : ''
  const body = [
    '@echo off',
    'chcp 65001 >nul',
    `cd /d "${DIR}"`,
    `"${JAVA}" ${flags}@"${argsTxt}" nogui >> "${CONSOLE_LOG}" 2>&1`,
  ].join('\r\n')
  fs.writeFileSync(RUN_BAT, body + '\r\n', 'utf8')
}

async function waitReady(timeoutMs = 180000) {
  const t0 = Date.now()
  while (Date.now() - t0 < timeoutMs) {
    if (rconEnabled()) {
      try {
        return await rcon('list', 3000)
      } catch {}
    } else if (fs.existsSync(CONSOLE_LOG)) {
      // 没开 RCON（比如用户的 MCS）：用日志里的 "Done (" 判断就绪
      const t = fs.readFileSync(CONSOLE_LOG, 'utf8')
      if (t.includes('Done (') || t.includes('RCON running on')) return 'ready (by log)'
    }
    await new Promise((r) => setTimeout(r, 2000))
  }
  throw new Error('等待服务器就绪超时（' + Math.round(timeoutMs / 1000) + 's）')
}

/** 端口是否有进程在听（不依赖服务器是否就绪） */
function portAlive(port) {
  return new Promise((resolve) => {
    const s = net.connect({ host: '127.0.0.1', port }, () => {
      s.destroy()
      resolve(true)
    })
    s.setTimeout(600, () => {
      s.destroy()
      resolve(false)
    })
    s.on('error', () => resolve(false))
  })
}

/** 端口上是否有活着的服务器（用户手动开的服没有 PID 文件/文件过期） */
async function rconAlive() {
  try {
    await rcon('list', 2000)
    return true
  } catch {
    return false
  }
}

async function start() {
  if (alive(readPid())) {
    log('已在运行，PID', readPid())
    return
  }
  // 🔴 PID 文件不可信（用户手动开的服没有它）：先看端口是否已经有服务器
  if (await rconAlive()) {
    log('端口上已有服务器在跑（不是本工具启动的），先手动停掉再 start')
    try { fs.rmSync(PID_FILE) } catch {}
    return
  }
  // 🔴 游戏端口被别的进程占了（最常见：客户端开了 LAN 世界）：硬起会 BindException + crash report
  if (await portAlive(gamePort())) {
    log('游戏端口 ' + gamePort() + ' 已被占用（可能是客户端 LAN 世界），先关掉占用者再 start')
    try { fs.rmSync(PID_FILE) } catch {}
    return
  }
  if (!fs.existsSync(path.join(DIR, 'eula.txt'))) {
    throw new Error('测试服还没装好：先跑 node tools/setup-testserver.mjs')
  }
  fs.mkdirSync(path.join(DIR, 'logs'), { recursive: true })
  buildRunBat()
  // 用 Start-Process 脱离 DSH 的 job object（和 launch-client.mjs 同一个教训）
  const ps = `Start-Process -FilePath '${RUN_BAT.replace(/'/g, "''")}' -WindowStyle Hidden`
  spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', ps], {
    stdio: 'ignore',
    windowsHide: true,
  })
  // 找 PID（按目录匹配，避免杀错别的 java）
  let pid = 0
  for (let i = 0; i < 30 && !pid; i++) {
    await new Promise((r) => setTimeout(r, 500))
    pid = javaPidsOfDir()[0] || 0
  }
  if (pid) fs.writeFileSync(PID_FILE, String(pid), 'utf8')
  log('已启动，PID', pid || '(未识别，看 console.log)')
  const list = await waitReady()
  log('就绪：', list.trim())
}

async function stop() {
  const pid = readPid()
  if (!alive(pid)) {
    log('没在运行')
    try {
      fs.rmSync(PID_FILE)
    } catch {}
    return
  }
  try {
    const t0 = Date.now()
    await rcon('stop', 5000)
    while (Date.now() - t0 < 40000) {
      if (!alive(pid)) {
        log('已优雅停止')
        try { fs.rmSync(PID_FILE) } catch {}
        return
      }
      await new Promise((r) => setTimeout(r, 1000))
    }
  } catch (e) {
    log('RCON stop 失败：', e.message)
  }
  log('强制结束 PID', pid)
  spawnSync('taskkill.exe', ['/PID', String(pid), '/F'], { windowsHide: true })
  try { fs.rmSync(PID_FILE) } catch {}
}

async function status() {
  const pid = readPid()
  let running = alive(pid)
  let external = false
  if (!running && (await rconAlive())) {
    running = true
    external = true
    try { fs.rmSync(PID_FILE) } catch {}
  }
  let rconOk = false
  let list = ''
  if (running && rconEnabled()) {
    try {
      list = (await rcon('list', 3000)).trim()
      rconOk = true
    } catch {}
  } else if (running) {
    rconOk = true // 没开 RCON 的服务器只报告进程状态
    list = 'no-rcon'
  }
  if (!running && await portAlive(gamePort())) {
    log('stopped（但端口 ' + gamePort() + ' 被占用，可能是客户端 LAN 世界）')
    process.exitCode = 1
    return
  }
  log(running ? 'running' : 'stopped', '| PID',
    external ? '(外部启动)' : (pid || '-'),
    '| game', gamePort(), '| rcon', rconEnabled() ? rconPort() : 'off',
    rconOk ? '| ' + list : '')
  process.exitCode = running ? 0 : 1
}

async function reset() {
  await stop()
  for (const d of ['testworld', 'logs']) {
    fs.rmSync(path.join(DIR, d), { recursive: true, force: true })
  }
  log('已重置测试世界')
}

/* ------------------------------------------------------------------ main --- */

const cmd = process.argv[2] || 'status'
try {
  if (cmd === 'start') await start()
  else if (cmd === 'stop') await stop()
  else if (cmd === 'status') await status()
  else if (cmd === 'reset') await reset()
  else if (cmd === 'console') {
    // 去掉 --dir 及其值，其余拼成一条服务器指令
    const rest = process.argv.slice(3)
    const parts = []
    for (let i = 0; i < rest.length; i++) {
      if (rest[i] === '--dir') {
        i++
        continue
      }
      if (rest[i].startsWith('--')) continue
      parts.push(rest[i])
    }
    const text = parts.join(' ')
    const r = await rcon(text, 10000)
    console.log(r)
  } else {
    console.error('未知命令：' + cmd + '（start|stop|status|console|reset）')
    process.exit(2)
  }
} catch (e) {
  console.error('[testserver] ❌', e.message || e)
  process.exit(1)
}
