/**
 * 编译并打包热重载 agent。
 *
 * 产物：tools/hotswap/hotswap-agent.jar
 * 用法：-javaagent:hotswap-agent.jar=<类文件目录>
 *
 * 为什么不放进 mod 的 build-mod.mjs：
 *   它是给**游戏 JVM** 用的独立 jar，和 mod 的构建完全无关，
 *   分开免得 mod 构建失败时连 agent 也没了。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SRC = path.join(HERE, 'hotswap')
const JAR_OUT = path.join(SRC, 'hotswap-agent.jar')

const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVAC = path.join(JDK, 'bin', 'javac.exe')
const JAR = path.join(JDK, 'bin', 'jar.exe')

const out = fs.mkdtempSync(path.join(os.tmpdir(), 'hotswap-'))
const src = path.join(SRC, 'HotSwapAgent.java')
if (!fs.existsSync(src)) {
  console.error('❌ 找不到 ' + src)
  process.exit(1)
}

const c = spawnSync(JAVAC, ['-encoding', 'UTF-8', '-d', out, src], { encoding: 'utf8' })
if (c.status !== 0) {
  console.error('❌ 编译失败\n' + (c.stdout || '') + (c.stderr || ''))
  process.exit(1)
}
console.log('✅ 编译成功')

// MANIFEST 里必须声明 Premain-Class，否则 -javaagent 不认
const manifest = path.join(out, 'MANIFEST.MF')
fs.writeFileSync(
  manifest,
  ['Manifest-Version: 1.0', 'Premain-Class: HotSwapAgent', 'Can-Redefine-Classes: true', 'Can-Retransform-Classes: true', ''].join('\r\n'),
  'utf8',
)

// 🔴 agent jar 正被运行中的游戏占用（它就是 -javaagent），直接覆盖会 EPERM。
//    先打到临时名，再尝试替换；替换不了就留一份 .next，下次启动前手动换。
const tmpJar = JAR_OUT + '.tmp'
try { fs.rmSync(tmpJar, { force: true }) } catch {}
const j = spawnSync(JAR, ['--create', '--file', tmpJar, '--manifest', manifest, '-C', out, 'HotSwapAgent.class'], {
  encoding: 'utf8',
})
if (j.status !== 0) {
  console.error('❌ 打包失败\n' + (j.stdout || '') + (j.stderr || ''))
  process.exit(1)
}
try {
  fs.renameSync(tmpJar, JAR_OUT)
  console.log('✅ 已打包 ' + JAR_OUT)
} catch {
  const next = JAR_OUT + '.next'
  try { fs.rmSync(next, { force: true }) } catch {}
  fs.renameSync(tmpJar, next)
  console.log('⚠️  agent jar 正被游戏占用，已写到 ' + next)
  console.log('    下次启动游戏前把 .next 改名回 hotswap-agent.jar 即可生效')
}
fs.rmSync(out, { recursive: true, force: true })
