/**
 * M6.2a 本地验收：两个 Mineflayer 客户端连本地 vanilla 测试服。
 *
 * 前置：
 *   - .data/vanilla-server 已启动（127.0.0.1:25665，online-mode=false）
 *   - ops.json 含 Sakura / Tester（离线 UUID）
 *
 * 覆盖：登录/spawn、聊天与回话、跟随、挖方块、放方块、断线重连。
 */
import assert from 'node:assert'
import { MineflayerBody } from '../bodies/mineflayer.mjs'
import { SakuraLite } from '../sakura.mjs'

const HOST = process.env.MC_HOST || '127.0.0.1'
const PORT = Number(process.env.MC_PORT || 25665)
const log = (...a) => console.log('[test]', ...a)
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

function dist(a, b) {
  return Math.hypot(a[0] - b[0], a[2] - b[2])
}

async function main() {
  const results = []
  const ok = (name) => { results.push(name); log('PASS', name) }

  const sakuraBody = new MineflayerBody({ host: HOST, port: PORT, username: 'Sakura', log })
  const tester = new MineflayerBody({ host: HOST, port: PORT, username: 'Tester', log })
  await Promise.all([sakuraBody.connect(), tester.connect()])
  await waitFor(() => sakuraBody.bot?.entity && tester.bot?.entity, 10000, 'both spawn')
  await sleep(1000) // 等第一轮窗口/物品同步
  ok('两个客户端登录并 spawn')
  log('positions', sakuraBody.position(), tester.position())

  // 给 Sakura 物品（Tester 是 op）
  tester.bot.chat('/give Sakura minecraft:stone 16')
  tester.bot.chat('/give Sakura minecraft:dirt 16')
  await waitFor(() => (sakuraBody.observe().inventory.stone || 0) > 0, 10000, 'give stone')
  ok('OP 命令发物品生效')

  // 聊天：SakuraLite 被点名后回话
  const sakura = new SakuraLite({ body: sakuraBody, log })
  sakura.start()
  tester.bot.chat('Sakura 你好')
  await waitFor(() => tester.chat.some((c) => c.from === 'Sakura' && c.text.length > 0), 10000, 'sakura reply')
  ok('Sakura 收到点名并回话')

  // 跟随：把 Tester 传送到 Sakura 旁边，再走远
  const sp = sakuraBody.position()
  tester.bot.chat(`/tp Tester ${sp[0] + 8} ${sp[1] + 1} ${sp[2]}`)
  await sleep(1500)
  const tp = tester.position()
  log('tester tp ->', tp)
  await waitFor(() => {
    const s = sakuraBody.position()
    return dist(s, tester.position()) <= 6
  }, 20000, 'follow tester')
  ok('跟随玩家（距离收敛到 ≤6）')

  sakura.stop()
  await sleep(500)

  // 挖方块：找 Sakura 脚下方块旁边的一格；破坏后应是空气
  const p = sakuraBody.position()
  const target = { x: p[0] + 2, y: p[1] - 1, z: p[2] }
  const before = sakuraBody.bot.blockAt(new (await import('vec3')).Vec3(target.x, target.y, target.z))?.name
  const dig = await sakuraBody.act('break_block', target)
  assert.equal(dig.ok, true, 'break_block 应成功：' + JSON.stringify(dig))
  const after = sakuraBody.bot.blockAt(new (await import('vec3')).Vec3(target.x, target.y, target.z))?.name
  assert.notEqual(after, before, '破坏后方块应变化')
  ok(`挖方块（${before} → ${after}）`)

  // 放方块：换一个干净位置（刚挖掉的位置会收到 dig 的 stale air update，矿层判断会误判）
  await sleep(1000)
  const placeTarget = { x: p[0] - 2, y: p[1], z: p[2] } // 脚下同层空气，下方是地面
  const place = await sakuraBody.act('place_block', { ...placeTarget, block: 'stone' })
  assert.equal(place.ok, true, 'place_block 应成功：' + JSON.stringify(place))
  await sleep(500)
  const placed = sakuraBody.bot.blockAt(new (await import('vec3')).Vec3(placeTarget.x, placeTarget.y, placeTarget.z))?.name
  assert.equal(placed, 'stone', '放置后应是 stone，实际 ' + placed)
  ok('放方块（stone）')

  // 断线重连
  await sakuraBody.close()
  await sleep(1500)
  const sakura2 = new MineflayerBody({ host: HOST, port: PORT, username: 'Sakura', log })
  await sakura2.connect()
  await waitFor(() => sakura2.bot?.entity, 10000, 'reconnect spawn')
  ok('断线重连（重新 spawn）')

  await tester.close()
  await sakura2.close()
  console.log('\nlocal-connect.test: PASS (' + results.length + ' 项)')
  results.forEach((r) => console.log(' -', r))
  process.exit(0)
}

main().catch((e) => {
  console.error('local-connect.test: FAIL:', e.message)
  process.exit(1)
})
