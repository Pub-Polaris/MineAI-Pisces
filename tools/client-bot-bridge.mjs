/**
 * client-bot-bridge.mjs — M6.2a：外部脑 ↔ dshmc 客户端 mod 的 HTTP 桥。
 *
 * 客户端 mod（BridgeClient）会 POST 状态到 http://127.0.0.1:18767/dshmc/state，
 * 并从同一响应里读 commands[] 执行。本进程：
 *   state → Body Contract observation → SakuraBrain 决策 → 旧 CommandExecutor 命令。
 *
 * 用法：
 *   node tools/client-bot-bridge.mjs [--port 18767] [--path /dshmc/state]
 *
 * 启动客户端示例（LittleSkin/authlib-injector 由 --bat 继承）：
 *   node tools/launch-client.mjs --bat "F:\SAK\1.21.1-NeoForge_21.1.267.bat" --server <host:port>
 *   （launch-client 已在 -Ddshmc.clientBot=true 时唤醒客户端控制半边）
 */
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { ClientModBody } from '../mc-bot/bodies/client-mod.mjs'
import { SakuraBrain } from '../mc-bot/brain/executor.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const log = (...a) => console.log('[client-bridge]', ...a)

function arg(name, fallback = null) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}
const PORT = Number(arg('port', 18767))
const PATH = String(arg('path', '/dshmc/state'))

const body = new ClientModBody({ log })
const brain = new SakuraBrain({ body, home: { x: 0, z: 0 }, log, intervalMs: 250 })
let busy = false
let lastStateAt = 0

const server = http.createServer(async (req, res) => {
  if (req.method === 'GET' && req.url === '/health') {
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(JSON.stringify({ ok: true, lastStateAt, commands: body.commands.length }))
    return
  }
  if (req.method !== 'POST' || !req.url.startsWith(PATH)) {
    res.writeHead(404).end('not found')
    return
  }
  let raw = ''
  req.on('data', (d) => { raw += d; if (raw.length > 2_000_000) req.destroy() })
  req.on('end', async () => {
    let state = null
    try { state = JSON.parse(raw) } catch { res.writeHead(400).end('bad json'); return }
    body.updateState(state)
    if (body.home) brain.home = body.home
    lastStateAt = Date.now()
    if (body.alive && !busy) {
      busy = true
      try {
        await brain.tick()
      } catch (e) {
        log('brain error:', e.message)
      } finally {
        busy = false
      }
    }
    const commands = body.drain()
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(JSON.stringify({ commands }))
  })
})

server.listen(PORT, '127.0.0.1', () => {
  log(`listening http://127.0.0.1:${PORT}${PATH}`)
  log('先在客户端 mod 的 config/dshmc.json 里把 bridge.url 指到这里，或启动时加 -Ddshmc.url=...')
})
