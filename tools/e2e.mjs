/**
 * e2e.mjs — 一条命令跑完"构建 → 部署到测试服 → 重启 → 自检 → 判定"。
 *
 * 替代原来的验证方式：开客户端（~60s 加载）→ 等她自己走到树边（几分钟）→ 人 grep 日志。
 * 现在：headless 专用服 + `/dshmc selftest`，一轮十几秒到一分钟。
 *
 * 用法：
 *   node tools/e2e.mjs                                  # 默认跑全部场景（.data/testserver）
 *   node tools/e2e.mjs --scenario pickup,walk           # 只跑指定场景
 *   node tools/e2e.mjs --no-build --keep                # 用现有 jar / 跑完不停服
 *   node tools/e2e.mjs --dir P:\MCS                     # 直接跑在用户的 MCS 服务器里
 *
 * 前置：目标服务器必须已经装好 NeoForge（run.bat + win_args.txt）并且开了 RCON。
 * 安装/配置见 docs/TESTSERVER.md。
 *
 * 退出码：0 = 全部 PASS；1 = 有 FAIL / 超时 / 环境失败。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const NODE = process.execPath

const ALL = 'pickup,walk,astar-budget,nofreeze,craft-chain,flee,respawn,explore,motives,trace,smelt,chest,place,store,memory,lowhp-eat,bridge,run,freelook'

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const SCENARIO = String(arg('scenario', ALL))
const DIR = path.resolve(String(arg('dir', path.join(ROOT, '.data', 'testserver'))))
const TIMEOUT_MS = Number(arg('timeout', 180)) * 1000
const NO_BUILD = Boolean(arg('no-build', false))
const KEEP = Boolean(arg('keep', false))
const CONSOLE_LOG = path.join(DIR, 'logs', 'console.log')

const log = (...a) => console.log('[e2e]', ...a)

function run(script, args, opts = {}) {
  const r = spawnSync(NODE, [path.join(HERE, script), ...args], {
    cwd: ROOT,
    encoding: 'utf8',
    windowsHide: true,
    ...opts,
  })
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') }
}

function saveFailure(tag, text) {
  const dir = path.join(ROOT, '.data', 'failures', new Date().toISOString().replace(/[:.]/g, '-') + '-' + tag)
  fs.mkdirSync(dir, { recursive: true })
  fs.writeFileSync(path.join(dir, 'console.log'), text, 'utf8')
  return dir
}

function main() {
  /* 0. 先停服：运行中的 JVM 会持有 mods 里的 jar（Windows/SMB 上删除/覆盖会 EPERM） */
  log('停止现有服务器（如果开着）…')
  run('testserver.mjs', ['stop', '--dir', DIR])

  /* 1. 构建 + 部署（只碰 <dir>/mods，不重写服务器配置） */
  if (!NO_BUILD) {
    log('构建 mod …')
    const b = run('build-mod.mjs', ['mc-mod'])
    if (b.code !== 0) {
      console.error(b.out)
      process.exit(1)
    }
  }
  log('部署到 ' + DIR + '\\mods …')
  const s = run('deploy-mod.mjs', ['--no-build', '--target', DIR])
  if (s.code !== 0) {
    console.error(s.out)
    process.exit(1)
  }

  /* 2. 启动（确保新 jar 生效） */
  log('启动服务器 …')
  const st = run('testserver.mjs', ['start', '--dir', DIR], { timeout: 180000 })
  if (st.code !== 0) {
    console.error(st.out)
    process.exit(1)
  }

  /* 3. 发自检指令 */
  log('触发自检：' + SCENARIO)
  const c = run('testserver.mjs', ['console', '--dir', DIR, `dshmc selftest ${SCENARIO}`])
  if (c.code !== 0) {
    console.error(c.out)
    run('testserver.mjs', ['stop', '--dir', DIR])
    process.exit(1)
  }

  /* 4. 等 [SELFTEST] DONE
   * 🔴 不能用"触发时的文件长度"当偏移：服务器重启/日志被截断后长度会倒退，
   *    切片会从中间开始，只看到最后几行（实测第一次就这么漏了 3 个 PASS）。
   *    改成：从最后一次 "[SELFTEST] 开始" 开始切。 */
  const t0 = Date.now()
  let text = ''
  let done = false
  while (Date.now() - t0 < TIMEOUT_MS) {
    if (fs.existsSync(CONSOLE_LOG)) {
      const all = fs.readFileSync(CONSOLE_LOG, 'utf8')
      const startAt = all.lastIndexOf('[SELFTEST] 开始')
      text = startAt >= 0 ? all.slice(startAt) : all
      if (text.includes('[SELFTEST] DONE')) {
        done = true
        break
      }
    }
    spawnSync('powershell.exe', ['-NoProfile', '-Command', 'Start-Sleep -Milliseconds 1000'], { windowsHide: true })
  }

  /* 5. 解析 */
  const lines = text.split(/\r?\n/).filter((l) => l.includes('[SELFTEST]'))
  const pass = lines.filter((l) => /\[SELFTEST\] \S+ PASS/.test(l))
  const fail = lines.filter((l) => /\[SELFTEST\] \S+ FAIL/.test(l))
  for (const l of lines) console.log('  ' + l.replace(/^.*\[SELFTEST\]/, '[SELFTEST]'))

  if (!done) {
    const dir = saveFailure('timeout', text)
    console.error(`[e2e] ❌ 超时：没等到 [SELFTEST] DONE（${TIMEOUT_MS / 1000}s）。日志：${dir}`)
    if (!KEEP) run('testserver.mjs', ['stop', '--dir', DIR])
    process.exit(1)
  }
  if (!KEEP) run('testserver.mjs', ['stop', '--dir', DIR])

  if (fail.length > 0) {
    const dir = saveFailure('fail', text)
    console.error(`[e2e] ❌ ${fail.length} 个场景失败。日志：${dir}`)
    process.exit(1)
  }
  log(`✅ 全部通过（${pass.length} 个 PASS）`)
  process.exit(0)
}

try {
  main()
} catch (e) {
  console.error('[e2e] ❌', e.message || e)
  process.exit(1)
}
