/**
 * 用法：node tools/deploy-mod.mjs [--no-build] [--target <服务器目录>]
 *
 * --target 指向一个**服务端根目录**（其下有 mods/），用于把 mod 部署到
 * 测试服（.data/testserver）或用户的 MCS（P:\MCS）。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const CLIENT_MODS = 'F:\\SAK\\.minecraft\\versions\\1.21.1-NeoForge_21.1.267\\mods'
const JAR = path.join(ROOT, 'mc-mod', 'build.jar')
const CONFIG = path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'bridge', 'Config.java')

/** --target <dir> → 部署到 <dir>/mods；否则部署到客户端的 mods */
function targets() {
  const i = process.argv.indexOf('--target')
  if (i < 0) return [CLIENT_MODS]
  const dir = process.argv[i + 1]
  if (!dir || dir.startsWith('--')) {
    console.error('❌ --target 需要一个目录')
    process.exit(1)
  }
  return [path.join(path.resolve(dir), 'mods')]
}

/** 从 Config.java 读 VERSION */
function version() {
  const t = fs.readFileSync(CONFIG, 'utf8')
  const m = /VERSION\s*=\s*"([^"]+)"/.exec(t)
  if (!m) throw new Error('读不到 Config.VERSION')
  return m[1]
}

function main() {
  if (!process.argv.includes('--no-build')) {
    const node = process.execPath
    const r = spawnSync(node, [path.join(HERE, 'build-mod.mjs'), 'mc-mod'], {
      cwd: ROOT,
      stdio: 'inherit',
    })
    if (r.status !== 0) {
      console.error('❌ 构建失败，不部署')
      process.exit(1)
    }
  }

  if (!fs.existsSync(JAR)) {
    console.error('❌ 没有 build.jar')
    process.exit(1)
  }

  for (const mods of targets()) {
    deployTo(mods)
  }
}

function deployTo(mods) {
  if (!fs.existsSync(mods)) {
    fs.mkdirSync(mods, { recursive: true })
    console.log('  已创建 mods 目录 ' + mods)
  }

  // 1) 清空所有旧版（包括中间跳过的版本）
  let removed = 0
  for (const f of fs.readdirSync(mods)) {
    if (/^dshmc-bridge-.*\.jar$/.test(f)) {
      fs.rmSync(path.join(mods, f), { force: true })
      console.log('  清掉旧版 ' + f)
      removed++
    }
  }

  // 2) 放新的一份
  const ver = version()
  const dest = path.join(mods, `dshmc-bridge-${ver}.jar`)
  fs.copyFileSync(JAR, dest)
  console.log('✅ 已部署 ' + dest + (removed ? `（清掉 ${removed} 个旧版）` : ''))

  // 3) 断言只剩一份（同 modid 两份 = 事件重复注册、按键状态打架）
  const left = fs.readdirSync(mods).filter((f) => /^dshmc-bridge-.*\.jar$/.test(f))
  if (left.length !== 1) {
    console.error('❌ 部署后仍有 ' + left.length + ' 个 dshmc jar：' + left.join(', '))
    process.exit(1)
  }
  console.log('✅ 校验通过：mods 里只有 ' + left[0])
}

main()
