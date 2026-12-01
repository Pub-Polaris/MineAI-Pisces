#!/usr/bin/env node
/**
 * test-astar.mjs — A* 的离线单测跑手
 *
 * 🔴 为什么有这东西：
 *   以前 A* 的每个 bug 都只能「改代码 → 编译 → 装进 mods → 重启客户端 30 秒 → 看日志」。
 *   四个 bug 试了四轮，一小时没了。这里把同样的验证压到 1 秒。
 *
 * 跑法：node tools/test-astar.mjs
 * 依赖：先跑过 node tools/build-mod.mjs mc-mod（会生成 mc-mod/.classpath.txt）
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.resolve(import.meta.dirname, '..')
const MOD = path.join(ROOT, 'mc-mod')
const SRC = path.join(MOD, 'src', 'com', 'dshmc', 'bridge')
const TEST = path.join(MOD, 'test')
const OUT = path.join(MOD, '.test-out')
const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVAC = path.join(JDK, 'bin', 'javac.exe')
const JAVA = path.join(JDK, 'bin', 'java.exe')

const cpFile = path.join(MOD, '.classpath.txt')
if (!fs.existsSync(cpFile)) {
  console.error('缺少 mc-mod/.classpath.txt —— 先跑：node tools/build-mod.mjs mc-mod')
  process.exit(1)
}
const classpath = fs.readFileSync(cpFile, 'utf8').trim()

const sources = [path.join(SRC, 'AStar.java'), path.join(SRC, 'FallProbe.java'), path.join(TEST, 'AStarTest.java'), path.join(TEST, 'FallProbeTest.java')]
for (const s of sources) {
  if (!fs.existsSync(s)) {
    console.error('缺源文件：' + s)
    process.exit(1)
  }
}

fs.rmSync(OUT, { recursive: true, force: true })
fs.mkdirSync(OUT, { recursive: true })

// 编译（用 argfile 避开命令行长度限制）
const argFile = path.join(OUT, 'javac.args')
fs.writeFileSync(
  argFile,
  ['-encoding', 'UTF-8', '-nowarn', '-d', OUT, '-cp', classpath, ...sources]
    .map((s) => (s.includes(' ') ? `"${s}"` : s))
    .join('\n'),
  'utf8',
)
const c = spawnSync(JAVAC, ['@' + argFile], { encoding: 'utf8' })
if (c.status !== 0) {
  console.error('❌ 编译失败')
  console.error(((c.stdout || '') + (c.stderr || '')).split('\n').slice(0, 30).join('\n'))
  process.exit(1)
}

// 运行
const mains = ['com.dshmc.bridge.AStarTest', 'com.dshmc.bridge.FallProbeTest']
let code = 0
for (const main of mains) {
  const r = spawnSync(JAVA, ['-cp', OUT + ';' + classpath, main], {
    encoding: 'utf8',
  })
  process.stdout.write(r.stdout || '')
  process.stderr.write(r.stderr || '')
  if (r.status) code = r.status
}
process.exit(code)
