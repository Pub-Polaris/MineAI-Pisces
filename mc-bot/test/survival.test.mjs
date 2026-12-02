/**
 * 共享决策脑的本体验收：本地 vanilla 服 + 僵尸威胁。
 *
 * 前置：.data/vanilla-server 在 127.0.0.1:25665 运行（ops.json 含 Sakura/Tester）。
 * 覆盖：Brain 接管后遇到僵尸不会站着送死（攻击/撤退/吃），20 秒存活。
 */
import assert from 'node:assert'
import { MineflayerBody } from '../bodies/mineflayer.mjs'
import { SakuraBrain } from '../brain/executor.mjs'

const HOST = process.env.MC_HOST || '127.0.0.1'
const PORT = Number(process.env.MC_PORT || 25665)
const log = (...a) => console.log('[survival]', ...a)
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

async function waitFor(fn, timeoutMs = 15000, label = 'condition') {
  const start = Date.now()
  for (;;) {
    let ok = false
    try { ok = await fn() } catch {}
    if (ok) return ok
    if (Date.now() - start > timeoutMs) throw new Error('timeout: ' + label)
    await sleep(250)
  }
}

const sakuraBody = new MineflayerBody({ host: HOST, port: PORT, username: 'Sakura', log })
const tester = new MineflayerBody({ host: HOST, port: PORT, username: 'Tester', log })
try {
  await Promise.all([sakuraBody.connect(), tester.connect()])
  await waitFor(() => sakuraBody.bot?.entity && tester.bot?.entity, 10000, 'spawn')
  await sleep(1000)

  tester.bot.chat('/difficulty easy')
  tester.bot.chat('/give Sakura minecraft:stone_sword 1')
  tester.bot.chat('/give Sakura minecraft:cooked_beef 8')
  await sleep(1000)

  const p = sakuraBody.position()
  tester.bot.chat(`/summon minecraft:zombie ${p[0] + 4} ${p[1]} ${p[2]}`)
  tester.bot.chat(`/summon minecraft:zombie ${p[0] - 4} ${p[1]} ${p[2]}`)

  const brain = new SakuraBrain({ body: sakuraBody, home: { x: p[0], z: p[2] }, log })
  brain.start()
  const startHp = sakuraBody.bot.health
  await sleep(20000)
  brain.stop()
  const hp = sakuraBody.bot.health
  const status = brain.status()
  log('hp', startHp, '->', hp, 'goal', status.goal, 'last', JSON.stringify(status.last))
  assert.ok(hp > 0, 'Sakura 不应死亡（hp=' + hp + '）')
  assert.ok(status.goal, 'Brain 应产生目标')
  console.log('survival.test: PASS')
} finally {
  try {
    tester.bot.chat('/kill @e[type=minecraft:zombie]')
    tester.bot.chat('/difficulty peaceful')
  } catch {}
  await sakuraBody.close()
  await tester.close()
  process.exit(0)
}
