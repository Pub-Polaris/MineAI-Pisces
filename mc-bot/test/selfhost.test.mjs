/**
 * M6.1 S 模式验收：selfhost 起服 → Mineflayer 加入 → 备份 → 停止。
 *
 * 前置：`P:\MCS\server.jar.vanilla-backup` 存在；`.data/vanilla-server/world` 可读。
 * 会创建 `.data/selfhost/selfhost-accept`，跑完保留（可手动删）。
 */
import assert from 'node:assert'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { MineflayerBody } from '../bodies/mineflayer.mjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..', '..')
const TOOL = path.join(ROOT, 'tools', 'selfhost.mjs')
const NAME = 'selfhost-accept'
const PORT = 25668
const log = (...a) => console.log('[selfhost-test]', ...a)

function run(args) {
  return execFileSync(process.execPath, [TOOL, ...args], {
    cwd: ROOT, encoding: 'utf8', timeout: 180000,
  })
}

const body = new MineflayerBody({ host: '127.0.0.1', port: PORT, username: 'Tester', log })
let started = false
try {
  log('start')
  const out = run(['start', '--world', path.join(ROOT, '.data', 'vanilla-server', 'world'),
    '--name', NAME, '--port', String(PORT), '--eula', '--force', '--bot'])
  assert.ok(out.includes('READY'), 'selfhost 应打印 READY：' + out)
  started = true

  // 等 selfhost 拉起的 Sakura(bot) 真正上线
  let st = ''
  for (let i = 0; i < 20; i++) {
    st = run(['status', '--name', NAME])
    if (st.includes('bot=on') && st.includes('Sakura')) break
    await new Promise((r) => setTimeout(r, 500))
  }
  log('status after bot:', st.trim())
  assert.ok(st.includes('bot=on'), '应看到 Sakura(bot) 已启动：' + st)
  assert.ok(st.includes('Sakura'), 'Sakura 应已上线：' + st)

  await body.connect(20000)
  const pos = body.position()
  log('joined', pos)
  assert.ok(Number.isFinite(pos[1]), '应拿到位置')

  log('backup')
  const b = run(['backup', '--name', NAME])
  assert.ok(b.includes('备份'), 'backup 应有输出：' + b)
  const backups = fs.readdirSync(path.join(ROOT, '.data', 'selfhost', NAME, 'backups'))
  assert.ok(backups.length >= 1, '应有至少一份备份')

  log('stop')
  const s = run(['stop', '--name', NAME])
  assert.ok(s.includes('已停止'), 'stop 应成功：' + s)
  started = false
  const st2 = run(['status', '--name', NAME])
  assert.ok(st2.includes('停止'), 'stop 后状态应为停止：' + st2)
  console.log('selfhost.test: PASS')
} catch (e) {
  console.error('selfhost.test: FAIL:', e.message)
  if (started) {
    try { run(['stop', '--name', NAME]) } catch {}
  }
  process.exitCode = 1
} finally {
  try { await body.close() } catch {}
}
