/**
 * mc-bot CLI：以 Mineflayer 无头客户端登录（C 模式原型），带断线重连。
 *
 * 用法：
 *   node mc-bot/main.mjs --host 127.0.0.1 --port 25665 --username Sakura
 */
import { MineflayerBody } from './bodies/mineflayer.mjs'
import { SakuraLite } from './sakura.mjs'

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : fallback
}

const cfg = {
  host: arg('host', '127.0.0.1'),
  port: Number(arg('port', 25665)),
  username: arg('username', 'Sakura'),
  version: arg('version', '1.21.1'),
}
const log = (...a) => console.log('[sakura]', ...a)

async function session() {
  const body = new MineflayerBody({ ...cfg, log })
  await body.connect()
  log('joined as', body.username, 'at', body.position())
  const sakura = new SakuraLite({ body, log, name: cfg.username })
  sakura.start()
  return { body, sakura }
}

async function main() {
  let backoff = 2000
  for (;;) {
    try {
      const { body, sakura } = await session()
      backoff = 2000
      await new Promise((resolve) => {
        const bot = body.bot
        bot.once('end', resolve)
        bot.once('kicked', resolve)
      })
      sakura.stop()
      await body.close()
      log('disconnected, reconnecting in', backoff, 'ms')
    } catch (e) {
      log('session error:', e?.message || e)
    }
    await new Promise((r) => setTimeout(r, backoff))
    backoff = Math.min(backoff * 2, 30000)
  }
}

main().catch((e) => {
  console.error(e)
  process.exit(1)
})
