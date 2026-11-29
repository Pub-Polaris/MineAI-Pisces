/**
 * world-restore.mjs — 管理 e2e 全量测试前自动做的世界快照。
 *
 * 快照位置：.data/world-backups/<服务器目录名>-<ISO 时间>/
 * （由 tools/e2e.mjs 在"停服之后、全量测试之前"创建，默认保留最近 5 份）
 *
 * 用法：
 *   node tools/world-restore.mjs --list
 *   node tools/world-restore.mjs --restore PCS-2026-11-29T... --dir P:\MCS --yes
 *
 * 恢复动作（必须 --yes）：
 *   1) 停服（testserver.mjs stop）
 *   2) 当前 world/ 改名为 world.pre-restore-<时间>（保留，不删）
 *   3) 把快照复制成 world/
 *   4) 启动（testserver.mjs start）
 *
 * 退出码：0 成功；1 执行失败；2 用法/安全检查拒绝。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const NODE = process.execPath
const BACKUP_BASE = path.join(ROOT, '.data', 'world-backups')

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const LIST = Boolean(arg('list', false))
const RESTORE = arg('restore', null)
const DIR_ARG = arg('dir', null)
const YES = Boolean(arg('yes', false))

function run(script, args, opts = {}) {
  const r = spawnSync(NODE, [path.join(HERE, script), ...args], {
    cwd: ROOT,
    encoding: 'utf8',
    windowsHide: true,
    ...opts,
  })
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') }
}

function stamp() {
  return new Date().toISOString().replace(/[:.]/g, '-')
}

function human(n) {
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB'
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + ' MB'
  return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB'
}

function dirSize(p) {
  let total = 0
  const stack = [p]
  while (stack.length > 0) {
    const cur = stack.pop()
    let entries = []
    try {
      entries = fs.readdirSync(cur, { withFileTypes: true })
    } catch {
      continue
    }
    for (const e of entries) {
      const full = path.join(cur, e.name)
      if (e.isDirectory()) stack.push(full)
      else {
        try {
          total += fs.statSync(full).size
        } catch {
          /* 忽略读不到的文件 */
        }
      }
    }
  }
  return total
}

function listBackups() {
  if (!fs.existsSync(BACKUP_BASE)) {
    console.log('（还没有世界快照：' + path.relative(ROOT, BACKUP_BASE) + '）')
    return 0
  }
  const names = fs.readdirSync(BACKUP_BASE).filter((n) => {
    try {
      return fs.statSync(path.join(BACKUP_BASE, n)).isDirectory()
    } catch {
      return false
    }
  })
  names.sort()
  if (names.length === 0) {
    console.log('（快照目录是空的）')
    return 0
  }
  console.log('世界快照（' + path.relative(ROOT, BACKUP_BASE) + '）：')
  for (const n of names) {
    const full = path.join(BACKUP_BASE, n)
    const st = fs.statSync(full)
    let levels = []
    try {
      levels = JSON.parse(fs.readFileSync(path.join(full, 'meta.json'), 'utf8')).levels || []
    } catch {
      levels = fs.readdirSync(full).filter((x) => {
        try { return fs.statSync(path.join(full, x)).isDirectory() } catch { return false }
      })
    }
    console.log('  ' + n)
    console.log('    世界 ' + (levels.join(', ') || '(未记录)') + ' · 大小 ' + human(dirSize(full))
      + ' · 时间 ' + st.mtime.toLocaleString())
  }
  console.log('\n恢复：node tools/world-restore.mjs --restore <上面的目录名> --dir <服务器目录> --yes')
  return 0
}

function restore() {
  if (!YES) {
    console.error('[restore] 恢复会覆盖当前世界，必须加 --yes')
    return 2
  }
  if (!DIR_ARG) {
    console.error('[restore] 缺少 --dir <服务器目录>（例如 --dir P:\\MCS）')
    return 2
  }
  const name = String(RESTORE)
  if (name.includes('/') || name.includes('\\') || name.includes('..')) {
    console.error('[restore] 快照名非法：' + name)
    return 2
  }
  const snap = path.join(BACKUP_BASE, name)
  if (!fs.existsSync(snap)) {
    console.error('[restore] 快照不存在：' + snap)
    return 2
  }
  const dir = path.resolve(String(DIR_ARG))
  if (!fs.existsSync(dir)) {
    console.error('[restore] 服务器目录不存在：' + dir)
    return 2
  }
  if (fs.existsSync(path.join(dir, 'world_nether')) || fs.existsSync(path.join(dir, 'world_the_end'))) {
    console.warn('[restore] 注意：检测到多个世界目录，本工具只恢复 world/，其余需手工处理')
  }

  console.log('[restore] 停止服务器 …')
  run('testserver.mjs', ['stop', '--dir', dir])

  const world = path.join(dir, 'world')
  let levels = []
  try {
    levels = JSON.parse(fs.readFileSync(path.join(snap, 'meta.json'), 'utf8')).levels || []
  } catch { /* 老快照：只有 world/ */ }
  if (levels.length === 0) {
    levels = fs.readdirSync(snap).filter((x) => {
      try { return fs.statSync(path.join(snap, x)).isDirectory() } catch { return false }
    })
  }
  const aside = 'pre-restore-' + stamp()
  for (const level of levels) {
    const target = path.join(dir, level)
    if (fs.existsSync(target)) {
      const moved = path.join(dir, level + '.' + aside)
      fs.renameSync(target, moved)
      console.log('[restore] 当前 ' + level + '/ 已改名：' + moved)
    }
    console.log('[restore] 复制快照 ' + level + '/ → ' + target)
    fs.cpSync(path.join(snap, level), target, { recursive: true })
  }

  console.log('[restore] 启动服务器 …')
  const st = run('testserver.mjs', ['start', '--dir', dir], { timeout: 180000 })
  process.stdout.write(st.out)
  if (st.code !== 0) {
    console.error('[restore] ❌ 服务器启动失败；快照已复制到 ' + dir + '，旧世界在 <世界>.' + aside)
    return 1
  }
  console.log('[restore] ✅ 已恢复快照 ' + name)
  console.log('[restore] 旧世界保留为 <世界>.' + aside + '（确认没问题后可手工删）')
  return 0
}

function main() {
  if (LIST) return listBackups()
  if (RESTORE) return restore()
  console.log(`用法：
  node tools/world-restore.mjs --list
  node tools/world-restore.mjs --restore <快照目录名> --dir <服务器目录> --yes

快照由 tools/e2e.mjs 在全量测试前自动创建（停服后拷贝 world/），默认保留最近 5 份。`)
  return 0
}

try {
  process.exit(main())
} catch (e) {
  console.error('[restore] ❌', e.message || e)
  process.exit(1)
}
