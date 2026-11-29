// build-mod.mjs — 不依赖 Gradle 的 NeoForge mod 编译脚本
// 原理：本机 .minecraft 里已经有 NeoForge 补丁后的客户端类（Mojang 映射），
// 加上版本 JSON 声明的 144 个库，就能直接用 javac 编译。
// 好处：不需要 Gradle、不需要访问 maven.neoforged.net（国内很慢）。

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'

const MC_DIR = 'F:\\SAK\\.minecraft'
const LIB = path.join(MC_DIR, 'libraries')
const VER = '1.21.1-NeoForge_21.1.267'
const VER_DIR = path.join(MC_DIR, 'versions', VER)
const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVAC = path.join(JDK, 'bin', 'javac.exe')
const JAR = path.join(JDK, 'bin', 'jar.exe')

const PROJ = process.argv[2] || path.join(process.env.TEMP || '.', 'mcmod_probe')
const SRC_DIR = path.join(PROJ, 'src')
const OUT_DIR = path.join(PROJ, 'out')
const CLASSES = path.join(PROJ, 'classes')

/** maven 坐标 → 本地 jar 路径 */
function coordToPath(coord) {
  const parts = String(coord).split(':')
  const [g, a, ver] = parts
  const cls = parts.length >= 4 ? parts[3] : ''
  const file = cls ? `${a}-${ver}-${cls}.jar` : `${a}-${ver}.jar`
  return path.join(LIB, ...g.split('.'), a, ver, file)
}

function buildClasspath() {
  const list = []
  // 1) NeoForge 21.1.267（含**被补丁过**的 MC 类，Mojang 映射名，必须放最前，
  //    这样同名的未补丁类会被官版覆盖时仍以补丁版为准）
  for (const f of ['neoforge-21.1.267-client.jar', 'neoforge-21.1.267-universal.jar']) {
    const p = path.join(LIB, 'net', 'neoforged', 'neoforge', '21.1.267', f)
    if (!fs.existsSync(p)) throw new Error('缺少 ' + p)
    list.push(p)
  }
  // 2) Mojang 官方映射的完整 1.21.1 客户端 jar —— 补上所有**未被 NeoForge 修改**的类
  //    （BlockPos / Direction / Vec3 / BlockState … 补丁 jar 里没有它们）
  const official = path.join(LIB, 'net', 'minecraft', 'client', '1.21.1', 'client-1.21.1-official.jar')
  if (fs.existsSync(official)) list.push(official)
  else throw new Error('缺少官方映射客户端 jar：' + official)

  // 3) 版本 JSON 声明的库（只取存在的，且不混入其它版本的 MC）
  const verJson = JSON.parse(fs.readFileSync(path.join(VER_DIR, `${VER}.json`), 'utf8'))
  let missing = 0
  for (const lib of verJson.libraries || []) {
    const p = coordToPath(lib.name)
    if (fs.existsSync(p)) list.push(p)
    else missing += 1
  }
  // 4) 版本主 jar
  const verJar = path.join(VER_DIR, `${VER}.jar`)
  if (fs.existsSync(verJar)) list.push(verJar)

  // 5) 工作区 libs/*.jar —— 编译期依赖（例如 Baritone 的 api jar）
  //    这些**只用于编译**，不打包进我们的 jar（运行时由 mods 目录提供）。
  const extraDir = path.resolve(SRC_DIR, '..', '..', 'libs')
  if (fs.existsSync(extraDir)) {
    for (const f of fs.readdirSync(extraDir)) {
      if (f.endsWith('.jar')) list.push(path.join(extraDir, f))
    }
  }
  return { list, missing, total: (verJson.libraries || []).length }
}

function findSources(dir, acc = []) {
  if (!fs.existsSync(dir)) return acc
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name)
    if (e.isDirectory()) findSources(p, acc)
    else if (e.name.endsWith('.java')) acc.push(p)
  }
  return acc
}

const { list, missing, total } = buildClasspath()
console.log(`classpath: ${list.length} 个 jar（版本 JSON 共 ${total}，缺 ${missing}）`)
// 把 classpath 落盘，给离线测试脚本用（tools/test-astar.mjs）
try {
  fs.writeFileSync(path.join(PROJ, '.classpath.txt'), list.join(';'), 'utf8')
} catch {
  /* 落盘失败不影响编译 */
}

const sources = findSources(SRC_DIR)
if (!sources.length) {
  console.error('没有 .java 源文件：' + SRC_DIR)
  process.exit(1)
}
console.log(`源文件: ${sources.length} 个`)

fs.rmSync(OUT_DIR, { recursive: true, force: true })
fs.mkdirSync(OUT_DIR, { recursive: true })
fs.mkdirSync(CLASSES, { recursive: true })

// 用 argfile 避开命令行长度限制
const argFile = path.join(PROJ, 'javac.args')
fs.writeFileSync(argFile, ['-encoding', 'UTF-8', '-nowarn', '-d', OUT_DIR, '-cp', list.join(';'), ...sources].map((s) => (s.includes(' ') ? `"${s}"` : s)).join('\n'), 'utf8')

const r = spawnSync(JAVAC, ['@' + argFile], { encoding: 'utf8' })
const text = (r.stdout || '') + (r.stderr || '')
if (r.status !== 0) {
  console.log(text.split('\n').slice(0, 40).join('\n'))
  console.error('❌ 编译失败 exit=' + r.status)
  process.exit(r.status || 1)
}
console.log('✅ 编译成功')

// 🔴 把 class 镜像一份到纯 ASCII 目录，供热重载 agent 监视。
//    原因：工程在 `E:\工程文件\...`，JVM 解码 -javaagent 参数按 ANSI 代码页走，
//    中文路径会变成 `E:\?��?????\...` —— agent 那边"目录不存在"。
//    手动 mklink 也不行（cmd 内部命令同样被编码弄坏），所以直接复制。
//    20 来个 class 文件，开销可以忽略。
try {
  const HOT = path.join(os.tmpdir(), 'dshmc-classes')
  fs.rmSync(HOT, { recursive: true, force: true })
  fs.mkdirSync(HOT, { recursive: true })
  fs.cpSync(OUT_DIR, HOT, { recursive: true })
  console.log('✅ 已镜像到 ' + HOT + '（热重载用）')
} catch (e) {
  console.log('（镜像失败，热重载不可用：' + e.message + '）')
}

// 打包成 mod jar
const meta = path.join(PROJ, 'META-INF', 'neoforge.mods.toml')
if (fs.existsSync(meta)) {
// 🔴 资源也要打进 jar：assets 里有语言文件（界面文案），pack.mcmeta 是资源包声明。
  //    只打 classes + META-INF 的话，F9 界面会显示原始的 translation key。
  const jarArgs = ['--create', '--file', path.join(PROJ, 'build.jar'), '-C', OUT_DIR, '.', '-C', PROJ, 'META-INF']
  for (const extra of ['assets', 'pack.mcmeta']) {
    if (fs.existsSync(path.join(PROJ, extra))) jarArgs.push('-C', PROJ, extra)
  }
  const r2 = spawnSync(JAR, jarArgs, { encoding: 'utf8' })
  if (r2.status !== 0) {
    console.log((r2.stdout || '') + (r2.stderr || ''))
    console.error('❌ 打包失败')
    process.exit(1)
  }
  console.log('✅ 已打包 ' + path.join(PROJ, 'build.jar'))
} else {
  console.log('（没有 META-INF/neoforge.mods.toml，跳过打包）')
}

/* ------------------------------------------------ 结构变更 vs 热重载 --- */
/**
 * 热重载只能改**方法体**。加字段/改签名/改父类在 HotSpot 里不允许 redefine，
 * 旧版只能等游戏里撞出一个 `NoSuchMethodError`（AStar 那次）才发现要重启。
 * 这里比较每个类的"结构签名"（javap -p 的字段+方法声明，不含字节码）：
 *   · 只有方法体变 → ✅ 可热更
 *   · 结构变     → ⚠️ 必须重启
 * 失败不影响构建（javap 不可用就静默跳过）。
 */
function reportStructureChanges() {
  try {
    const JAVAP = path.join(JDK, 'bin', 'javap.exe')
    const storeFile = path.join(PROJ, '.structure.json')
    const prev = fs.existsSync(storeFile) ? JSON.parse(fs.readFileSync(storeFile, 'utf8')) : {}
    const next = {}
    const structural = []
    for (const f of findSources(SRC_DIR)) {
      const rel = path.relative(SRC_DIR, f).replace(/\\/g, '/')
      // SRC_DIR 已经是 .../src，里面就是 com/dshmc/...，类名直接由相对路径拼
      const cls = rel.replace(/\.java$/, '').replace(/\//g, '.')
      const r = spawnSync(JAVAP, ['-p', '-cp', OUT_DIR, cls], { encoding: 'utf8' })
      if (r.status !== 0) continue
      // 去掉行号/常量值噪声，只留声明行
      const sig = (r.stdout || '')
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l && !l.startsWith('Compiled from'))
        .join('\n')
      const hash = require_hash(sig)
      next[cls] = hash
      if (prev[cls] && prev[cls] !== hash) structural.push(cls)
    }
    fs.writeFileSync(storeFile, JSON.stringify(next, null, 2), 'utf8')
    const changed = Object.keys(next).filter((c) => prev[c] !== next[c])
    if (Object.keys(prev).length === 0) {
      console.log('✅ 已记录结构签名（' + Object.keys(next).length + ' 个类），下次构建可判断能否热更')
    } else if (structural.length) {
      console.log('⚠️  结构变更（加字段/改方法签名）→ 热重载不可用，必须重启：' + structural.join(', '))
    } else if (changed.length) {
      console.log('✅ 只有方法体变化 → 可热重载（' + changed.length + ' 个类）')
    }
  } catch {
    /* 诊断功能，失败不挡构建 */
  }
}

import crypto from 'node:crypto'
function require_hash(s) {
  return crypto.createHash('sha1').update(s).digest('hex').slice(0, 12)
}

reportStructureChanges()
