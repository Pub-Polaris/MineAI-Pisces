import assert from 'node:assert'
import { spawn } from 'node:child_process'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..', '..')
const PORT = 18767
const URL = `http://127.0.0.1:${PORT}/dshmc/state`
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const child = spawn(process.execPath, [path.join(ROOT, 'tools', 'client-bot-bridge.mjs'), '--port', String(PORT)], {
  cwd: ROOT, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true,
})
let logs = ''
child.stdout.on('data', (d) => { logs += d })
child.stderr.on('data', (d) => { logs += d })

function state(patch = {}) {
  return {
    inWorld: true,
    player: { name: 'Sakura', x: 0, y: 64, z: 0, health: 20, food: 20, onGround: true, inWater: false, ...patch.player },
    dimension: 'minecraft:overworld',
    dayTime: 6000,
    home: { x: 0, y: 64, z: 0 },
    inventory: patch.inventory ?? [{ slot: 0, item: 'minecraft:stone_sword', count: 1 }],
    blocks: { below: 'minecraft:grass_block', above: 'minecraft:air', light: 15 },
    entities: patch.entities ?? [],
    players: patch.players ?? [],
    chat: patch.chat ?? [],
  }
}

async function post(s) {
  const r = await fetch(URL, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(s) })
  return await r.json()
}

try {
  for (let i = 0; i < 30; i++) {
    try { const r = await fetch(`http://127.0.0.1:${PORT}/health`); if (r.ok) break } catch {}
    await sleep(200)
  }
  const r1 = await post(state())
  assert.ok(Array.isArray(r1.commands), 'response.commands 应是数组')
  assert.ok(r1.commands.length >= 1, '应产生至少一条命令：' + JSON.stringify(r1))
  assert.ok(r1.commands.some((c) => c.action === 'digNearest' || c.action === 'task'), '无木头应去采集：' + JSON.stringify(r1.commands))

  const r2 = await post(state({ chat: [{ text: '<Tester> Sakura 你好', at: Date.now() }] }))
  assert.ok(r2.commands.some((c) => c.action === 'say'), '被点名应回话：' + JSON.stringify(r2.commands))

  console.log('client-bridge.test: PASS')
} catch (e) {
  console.error('client-bridge.test: FAIL:', e.message)
  console.error(logs.slice(-2000))
  process.exitCode = 1
} finally {
  child.kill()
  setTimeout(() => process.exit(process.exitCode || 0), 500)
}
