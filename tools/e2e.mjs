/**
 * e2e.mjs — 一条命令跑完"构建 → 部署 → 重启 → 自检 → 判定"。
 *
 * 测试分三层（详见 docs/TESTING.md）：
 *   L0 离线门禁：test-brain / test-astar / run-all / check-linkage（几秒，改完必跑）
 *   L1 安全回归：--quick（不改世界、不重启可选）← 日常用这个
 *   L2 全量：会改世界（放箱/岩浆壕沟/挖块/塞物品）← 只在 .data/testserver 跑
 *
 * 用法：
 *   node tools/e2e.mjs --quick                          # 安全集，默认目标 .data/testserver
 *   node tools/e2e.mjs --quick --no-restart --yes       # 对运行中的服发 selftest（不重启）
 *   node tools/e2e.mjs --dry-run --quick --dir P:\MCS   # 只打印计划，不碰服务器
 *   node tools/e2e.mjs                                  # 全量（会先停服、备份 world、再跑）
 *   node tools/e2e.mjs --scenario pickup,walk           # 只跑指定场景
 *   node tools/e2e.mjs --no-build --keep                # 用现有 jar / 跑完不停服
 *   node tools/e2e.mjs --fast --scenario pickup         # 迭代：服务器在跑就直接复用（不构建/不重启）
 *   node tools/e2e.mjs --slow                          # 额外跑烧炼/下矿/种田等慢场景（默认跳过）
 *   node tools/e2e.mjs --dir P:\MCS --quick --yes        # 真服只跑安全集（仍需 --yes）
 *   node tools/e2e.mjs --dir P:\MCS --allow-world-changes --yes  # 真服全量（自动快照）
 *
 * 世界稳定性规则：
 *   · 默认目标就是 .data/testserver，日常不要指向 P:\MCS；
 *   · 非 .data 服务器上**任何操作都要 --yes**（防止误停服）；
 *   · 非 .data 服务器上跑"会改世界"的场景还要 --allow-world-changes；
 *   · 全量跑之前**先停服、再快照** <dir>/world → .data/world-backups/（保留最近 N 份）；
 *   · 回滚用 node tools/world-restore.mjs --list / --restore <name> --dir <dir> --yes。
 *
 * 前置：目标服务器必须已经装好 NeoForge（run.bat + win_args.txt）并且开了 RCON。
 * 安装/配置见 docs/TESTSERVER.md。
 *
 * 退出码：0 = 全部 PASS；1 = 有 FAIL / 超时 / 环境失败；2 = 用法/安全检查拒绝。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const NODE = process.execPath

const ALL = 'pickup,walk,astar-budget,nofreeze,craft-chain,flee,respawn,explore,motives,trace,smelt,chest,place,store,memory,lowhp-eat,bridge,run,freelook,use,sleep,door-walk,companion,together,house,farm,talk,pit-escape,farm-loop,mine,ride,talk-reply,shelter,wall-probe,fall-guard,daily-plan,bridge-ahead,stair-mine,explore-unknown,mine-down,tidy,talk-memory,talk-persist,motive-24h,yard,drown-escape,home-stock,policy-hybrid,home-anchor,ride-boat,home-light,torch-around,combat-pacing,combat-kite,armor-equip,bed-craft,sleep-night,base-camp,cook-meat,camp-repair,torch-player,follow-assist,mood-state,creeper-fuse,craft-sword,stats,respawn-safe,wander-unstick,wander-no-target,respawn-safe-loop,night-shelter,phantom-guard,death-recover'
/** 不改世界的场景（只走路/只读文件，或改完会还原）：日常回归用这一组 */
const QUICK = 'walk,astar-budget,nofreeze,trace,run,freelook,motives,memory'
const QUICK_SET = new Set(QUICK.split(','))
/** 慢场景：烧炼/下矿/种田（2026-12-02 用户口径：这些先不测，默认跳过；--slow 才跑） */
const SLOW = 'smelt,mine,stair-mine,mine-down,farm,farm-loop'
const SLOW_SET = new Set(SLOW.split(','))

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const SLOW_TOO = Boolean(arg('slow', false))
const DEFAULT_SET = SLOW_TOO
  ? ALL
  : ALL.split(',').filter((s) => s && !SLOW_SET.has(s)).join(',')
const SCENARIO = String(arg('scenario', arg('quick', false) ? QUICK : DEFAULT_SET))
const ALLOW_WORLD = Boolean(arg('allow-world-changes', false))
const DIR = path.resolve(String(arg('dir', path.join(ROOT, '.data', 'testserver'))))
const TIMEOUT_MS = Number(arg('timeout', 360)) * 1000
const NO_BUILD = Boolean(arg('no-build', false))
const KEEP = Boolean(arg('keep', false))
const DRY_RUN = Boolean(arg('dry-run', false))
const NO_RESTART = Boolean(arg('no-restart', false))
const FRESH = Boolean(arg('fresh', false))
/** --fast：不构建、不部署、若服务器已在跑就直接挂上去跑（迭代单场景时最快） */
const FAST = Boolean(arg('fast', false))
const YES = Boolean(arg('yes', false))
const KEEP_BACKUPS = Math.max(1, Number(arg('keep-backups', 5)) || 5)
const CONSOLE_LOG = path.join(DIR, 'logs', 'console.log')
const IS_TEST_DIR = DIR.includes(path.sep + '.data' + path.sep)
const MUTATING = SCENARIO.split(',').filter((s) => s && !QUICK_SET.has(s))
const MODE = MUTATING.length > 0 ? '全量·会改世界' : '安全集·不改世界'

/* 安全闸 1：非 .data 服务器任何操作都要显式 --yes（防止误停用户的服） */
if (!IS_TEST_DIR && !YES) {
  console.error('[e2e] 目标不是 .data 测试服：' + DIR)
  console.error('      真服操作必须加 --yes（避免误停服）；日常只跑安全集：--quick --yes')
  console.error('      先看计划不动作：--dry-run --quick --yes')
  process.exit(2)
}

/* 安全闸 2：非 .data 服务器上不允许"会改世界"的场景，除非显式 --allow-world-changes */
if (MUTATING.length > 0 && !IS_TEST_DIR && !ALLOW_WORLD) {
  console.error('[e2e] 拒绝在真实服务器上跑会改世界的场景：' + MUTATING.join(','))
  console.error('      只跑安全集：--quick --yes')
  console.error('      确实要在真服全量：--allow-world-changes --yes（会先停服并自动备份 world/）')
  process.exit(2)
}

const log = (...a) => console.log('[e2e]', ...a)

/** 进程内睡眠（之前每 1s spawn 一个 powershell Start-Sleep，光进程开销就很大） */
function sleep(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms)
}

/** 服务器当前是否在跑（--fast 用） */
function serverRunning() {
  const r = run('testserver.mjs', ['status', '--dir', DIR])
  return /running/i.test(r.out)
}

/** 从 server.properties 读 level-name（测试服默认叫 testworld，不是 world！） */
function levelNames(dir) {
  let base = 'world'
  try {
    const props = fs.readFileSync(path.join(dir, 'server.properties'), 'utf8')
    for (const line of props.split(/\r?\n/)) {
      if (line.startsWith('level-name=')) base = line.slice('level-name='.length).trim() || 'world'
    }
  } catch { /* 没有 properties 就用 world */ }
  const names = [base, base + '_nether', base + '_the_end']
    .filter((n) => fs.existsSync(path.join(dir, n)))
  return names.length ? names : [base]
}

/** 全量测试前给世界做快照（level-name 对应的世界目录），保留最近 N 份。调用前必须已停服。 */
function backupWorld(dir) {
  const names = levelNames(dir).filter((n) => fs.existsSync(path.join(dir, n)))
  if (names.length === 0) return null
  const base = path.join(ROOT, '.data', 'world-backups')
  const stamp = new Date().toISOString().replace(/[:.]/g, '-')
  const dest = path.join(base, path.basename(dir) + '-' + stamp)
  fs.mkdirSync(dest, { recursive: true })
  for (const n of names) fs.cpSync(path.join(dir, n), path.join(dest, n), { recursive: true })
  fs.writeFileSync(path.join(dest, 'meta.json'),
    JSON.stringify({ source: dir, levels: names, at: new Date().toISOString() }, null, 2), 'utf8')
  const all = fs.readdirSync(base)
    .filter((n) => n.startsWith(path.basename(dir) + '-'))
    .sort()
  for (const old of all.slice(0, Math.max(0, all.length - KEEP_BACKUPS))) {
    fs.rmSync(path.join(base, old), { recursive: true, force: true })
  }
  return dest
}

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

/** 发 selftest 并等 [SELFTEST] DONE；返回 { text, done } */
function triggerAndWait() {
  log('触发自检：' + SCENARIO)
  const c = run('testserver.mjs', ['console', '--dir', DIR, `dshmc selftest ${SCENARIO}`])
  if (c.code !== 0) {
    console.error(c.out)
    return { text: c.out, done: false, rc: 1 }
  }

  /* 🔴 不能用"触发时的文件长度"当偏移：服务器重启/日志被截断后长度会倒退，
   *    切片会从中间开始，只看到最后几行（实测第一次就这么漏了 3 个 PASS）。
   *    改成：从最后一次 "[SELFTEST] 开始" 开始切。 */
  const t0 = Date.now()
  let text = ''
  let done = false
  let offset = 0
  while (Date.now() - t0 < TIMEOUT_MS) {
    try {
      const size = fs.statSync(CONSOLE_LOG).size
      if (size < offset) offset = 0            // 日志被截断/轮转
      if (size > offset) {
        const fd = fs.openSync(CONSOLE_LOG, 'r')
        try {
          const buf = Buffer.alloc(size - offset)
          fs.readSync(fd, buf, 0, buf.length, offset)
          text += buf.toString('utf8')
          offset = size
        } finally {
          fs.closeSync(fd)
        }
        const startAt = text.lastIndexOf('[SELFTEST] 开始')
        const view = startAt >= 0 ? text.slice(startAt) : text
        if (view.includes('[SELFTEST] DONE')) {
          text = view
          done = true
          break
        }
      }
    } catch { /* 文件还没建好，等下一轮 */ }
    sleep(250)
  }
  return { text, done, rc: 0, elapsedMs: Date.now() - t0 }
}

function parse(text) {
  const lines = text.split(/\r?\n/).filter((l) => l.includes('[SELFTEST]'))
  const pass = lines.filter((l) => /\[SELFTEST\] \S+ PASS/.test(l))
  const fail = lines.filter((l) => /\[SELFTEST\] \S+ FAIL/.test(l))
  for (const l of lines) console.log('  ' + l.replace(/^.*\[SELFTEST\]/, '[SELFTEST]'))
  return { pass, fail }
}

function main() {
  const tMain0 = Date.now()
  const needsBackup = MUTATING.length > 0 && !NO_RESTART

  if (DRY_RUN) {
    log('[dry-run] 目标=' + DIR)
    log('[dry-run] 模式=' + MODE + ' 场景=' + SCENARIO)
    log('[dry-run] 停服/构建/部署/启动=' + (NO_RESTART ? '否（--no-restart）' : '是'))
    log('[dry-run] 世界快照=' + (needsBackup ? '是（.data/world-backups/，保留 ' + KEEP_BACKUPS + ' 份）' : '否'))
    log('[dry-run] 跑完停服=' + (KEEP || NO_RESTART ? '否' : '是'))
    return 0
  }

  if (FAST) {
    if (FRESH) {
      console.error('[e2e] --fast 不能和 --fresh 一起用（--fresh 必须重启服务器）')
      return 2
    }
    if (serverRunning()) {
      log('--fast：服务器已在跑，直接跑场景（不构建/不部署/不重启）')
      const r = triggerAndWait()
      const { pass, fail } = parse(r.text)
      if (!r.done) {
        const dir = saveFailure('timeout', r.text)
        console.error('[e2e] ❌ 超时：没等到 [SELFTEST] DONE（' + TIMEOUT_MS / 1000 + 's）。日志：' + dir)
        return 1
      }
      log('场景耗时 ' + ((r.elapsedMs || 0) / 1000).toFixed(1) + 's')
      if (fail.length > 0) {
        const dir = saveFailure('fail', r.text)
        console.error('[e2e] ❌ ' + fail.length + ' 个场景失败。日志：' + dir)
        return 1
      }
      log('✅ 全部通过（' + pass.length + ' 个 PASS）')
      return 0
    }
    log('--fast：服务器没在跑，按正常流程启动一次（之后重跑会自动复用）')
  }

  if (NO_RESTART) {
    log('模式=' + MODE + ' 目标=' + DIR + '（--no-restart：不重启、直接对运行中的服发 selftest）')
    const r = triggerAndWait()
    const { pass, fail } = parse(r.text)
    if (!r.done) {
      const dir = saveFailure('timeout', r.text)
      console.error(`[e2e] ❌ 超时：没等到 [SELFTEST] DONE（${TIMEOUT_MS / 1000}s）。日志：${dir}`)
      return 1
    }
    if (fail.length > 0) {
      const dir = saveFailure('fail', r.text)
      console.error(`[e2e] ❌ ${fail.length} 个场景失败。日志：${dir}`)
      return 1
    }
    log(`✅ 全部通过（${pass.length} 个 PASS）`)
    return 0
  }

  log('目标=' + DIR)
  log('模式=' + MODE + ' 场景=' + SCENARIO)
  const tPrep0 = Date.now()

  /* 0. 先停服：运行中的 JVM 会持有 mods 里的 jar（Windows/SMB 上删除/覆盖会 EPERM） */
  log('停止现有服务器（如果开着）…')
  run('testserver.mjs', ['stop', '--dir', DIR])

  /* 0a. --fresh：删掉测试世界重建。测试服世界会被前几轮场景改脏（坑/岩浆/高台），
         脏世界会让 walk/run/motives 这类场景莫名 no-path —— 干净世界才可复现。 */
  if (FRESH) {
    for (const n of levelNames(DIR)) {
      const w = path.join(DIR, n)
      if (!fs.existsSync(w)) continue
      try {
        fs.rmSync(w, { recursive: true, force: true })
        log('已删除世界 ' + n + '（--fresh）')
      } catch (e) {
        console.error('❌ 删除世界失败：' + n + ' ' + e.message)
        return 1
      }
    }
  }

  /* 0b. 停服之后再做快照，避免拷贝到写了一半的世界 */
  if (needsBackup && !FRESH) {
    const b = backupWorld(DIR)
    log(b ? '世界快照：' + path.relative(ROOT, b) : '世界快照：跳过（没有 world/ 目录）')
  } else {
    log('安全集：不改世界，无需快照')
  }

  /* 1. 构建 + 部署（只碰 <dir>/mods，不重写服务器配置） */
  if (!NO_BUILD) {
    log('构建 mod …')
    const b = run('build-mod.mjs', ['mc-mod'])
    if (b.code !== 0) {
      console.error(b.out)
      return 1
    }
  }
  log('部署到 ' + DIR + '\\mods …')
  const s = run('deploy-mod.mjs', ['--no-build', '--target', DIR])
  if (s.code !== 0) {
    console.error(s.out)
    return 1
  }

  log('准备阶段（停服/快照/构建/部署）耗时 '
      + ((Date.now() - tPrep0) / 1000).toFixed(1) + 's')
  /* 2. 启动（确保新 jar 生效） */
  log('启动服务器 …')
  const tStart0 = Date.now()
  const st = run('testserver.mjs', ['start', '--dir', DIR], { timeout: 180000 })
  if (st.code !== 0) {
    console.error(st.out)
    return 1
  }

  /* 2b. 测试服统一和平难度：mob 会把自检打断（史莱姆追着打死，实测 L2 全红）。
   *     真实服不要改这里（那是生存世界）。 */
  if (IS_TEST_DIR) {
    run('testserver.mjs', ['console', '--dir', DIR, 'difficulty peaceful'])
    run('testserver.mjs', ['console', '--dir', DIR, 'gamerule doMobSpawning false'])
  }

  log('启动耗时 ' + ((Date.now() - tStart0) / 1000).toFixed(1) + 's')
  /* 3-4. 触发并等待 */
  const r = triggerAndWait()
  log('场景耗时 ' + ((r.elapsedMs || 0) / 1000).toFixed(1) + 's')
  if (r.rc !== 0) {
    run('testserver.mjs', ['stop', '--dir', DIR])
    return 1
  }
  const { pass, fail } = parse(r.text)

  if (!r.done) {
    const dir = saveFailure('timeout', r.text)
    console.error(`[e2e] ❌ 超时：没等到 [SELFTEST] DONE（${TIMEOUT_MS / 1000}s）。日志：${dir}`)
    if (!KEEP) run('testserver.mjs', ['stop', '--dir', DIR])
    return 1
  }
  if (!KEEP) run('testserver.mjs', ['stop', '--dir', DIR])

  if (fail.length > 0) {
    const dir = saveFailure('fail', r.text)
    console.error(`[e2e] ❌ ${fail.length} 个场景失败。日志：${dir}`)
    return 1
  }
  log('总耗时 ' + ((Date.now() - tMain0) / 1000).toFixed(1) + 's')
  log(`✅ 全部通过（${pass.length} 个 PASS）`)
  return 0
}

try {
  process.exit(main())
} catch (e) {
  console.error('[e2e] ❌', e.message || e)
  process.exit(1)
}
