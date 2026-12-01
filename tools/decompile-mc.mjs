/**
 * decompile-mc.mjs — 反编译本地 Minecraft 1.21.1 jar 的指定类，供"按代码说话"用。
 *
 * 为什么不用 Gradle：本机已有 NeoForge 安装和 Mojang 官方映名的完整客户端 jar，
 * 用 Vineflower（放 .data，不入库）就能直接出等价的 Java 源码。
 *
 * 用法：
 *   node tools/decompile-mc.mjs                         # 默认反编译本次要看的类
 *   node tools/decompile-mc.mjs --classes net/minecraft/world/level/Level,...
 *   node tools/decompile-mc.mjs --out .data/mc-src/1.21.1 --force
 *
 * 输出：<out>/<包路径>/<类>.java（默认 .data/mc-src/1.21.1）
 */
import fs from 'node:fs'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const MC_DIR = 'F:\\SAK\\.minecraft'
const LIB = path.join(MC_DIR, 'libraries')
const VER = '1.21.1-NeoForge_21.1.267'
const VER_DIR = path.join(MC_DIR, 'versions', VER)
const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVA = path.join(JDK, 'bin', 'java.exe')
const VINEFLOWER = path.join(ROOT, '.data', 'vineflower-1.11.1.jar')

const arg = (name, fallback) => {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const DEFAULT_CLASSES = [
  'net/minecraft/world/level/Level',
  'net/minecraft/server/level/ServerLevel',
  'net/minecraft/world/entity/player/Player',
  'net/minecraft/world/entity/player/Inventory',
  'net/minecraft/world/entity/monster/Creeper',
  'net/minecraft/world/entity/ai/goal/SwellGoal',
]
const CLASSES = String(arg('classes', DEFAULT_CLASSES.join(',')))
  .split(',').map((s) => s.trim()).filter(Boolean)
const OUT = path.resolve(ROOT, String(arg('out', '.data/mc-src/1.21.1')))
const FORCE = Boolean(arg('force', false))

if (!fs.existsSync(VINEFLOWER)) {
  console.error('缺少反编译工具：' + VINEFLOWER)
  console.error('下载：curl -4 -L -o <path> https://repo1.maven.org/maven2/org/vineflower/vineflower/1.11.1/vineflower-1.11.1.jar')
  process.exit(2)
}

/** 本机可用的 MC 相关 jar，NeoForge 补丁版优先 */
function mcJars() {
  const list = []
  const add = (p) => { if (fs.existsSync(p) && !list.includes(p)) list.push(p) }
  add(path.join(LIB, 'net', 'neoforged', 'neoforge', '21.1.267', 'neoforge-21.1.267-client.jar'))
  add(path.join(LIB, 'net', 'neoforged', 'neoforge', '21.1.267', 'neoforge-21.1.267-universal.jar'))
  add(path.join(LIB, 'net', 'minecraft', 'client', '1.21.1', 'client-1.21.1-official.jar'))
  add(path.join(VER_DIR, VER + '.jar'))
  try {
    const json = JSON.parse(fs.readFileSync(path.join(VER_DIR, VER + '.json'), 'utf8'))
    for (const lib of json.libraries || []) {
      const parts = String(lib.name).split(':')
      const [g, a, ver, cls = ''] = parts
      const file = cls ? `${a}-${ver}-${cls}.jar` : `${a}-${ver}.jar`
      add(path.join(LIB, ...g.split('.'), a, ver, file))
    }
  } catch { /* 版本 json 读不到就只用三个主 jar */ }
  return list
}

/** 一次列出 jar 内容（大 jar 的清单超过 1MB，spawnSync 默认 buffer 会截断） */
function jarEntries(jar, cache) {
  if (cache.has(jar)) return cache.get(jar)
  const r = spawnSync(path.join(JDK, 'bin', 'jar.exe'), ['tf', jar], {
    encoding: 'utf8', windowsHide: true, maxBuffer: 128 * 1024 * 1024,
  })
  const set = new Set((r.stdout || '').split(/\r?\n/).filter(Boolean))
  cache.set(jar, set)
  return set
}

const jars = mcJars()
const cache = new Map()
const groups = new Map()
for (const cls of CLASSES) {
  const jar = jars.find((j) => jarEntries(j, cache).has(cls + '.class'))
  if (!jar) {
    console.error('❌ 所有 jar 里都没有 ' + cls)
    continue
  }
  if (!groups.has(jar)) groups.set(jar, [])
  groups.get(jar).push(cls)
}
if (groups.size === 0) process.exit(1)

if (FORCE && fs.existsSync(OUT)) fs.rmSync(OUT, { recursive: true, force: true })
fs.mkdirSync(OUT, { recursive: true })

let failed = 0
for (const [jar, classes] of groups) {
  console.log('反编译 ' + path.basename(jar) + ' → ' + classes.join(', '))
  const args = ['-jar', VINEFLOWER, '--folder', '--silent']
  for (const c of classes) args.push('--only=' + c)
  for (const ext of jars) {
    if (ext === jar) continue
    args.push('-e=' + ext)
  }
  args.push(jar, OUT)
  const r = spawnSync(JAVA, args, { encoding: 'utf8', windowsHide: true })
  if (r.status !== 0) {
    failed++
    console.error('❌ ' + path.basename(jar) + ' 失败：' + (r.stdout || '') + (r.stderr || ''))
  }
}

const produced = []
for (const cls of CLASSES) {
  const f = path.join(OUT, cls + '.java')
  if (fs.existsSync(f)) produced.push(path.relative(ROOT, f) + '  (' + fs.statSync(f).size + 'B)')
}
console.log('输出目录：' + path.relative(ROOT, OUT))
for (const p of produced) console.log('  ' + p)
process.exit(failed === 0 ? 0 : 1)
