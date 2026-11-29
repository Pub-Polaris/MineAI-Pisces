/**
 * setup-testserver.mjs — 装一个 headless 的 NeoForge 1.21.1 专用服（给机器人用）。
 *
 * 为什么不用客户端：
 *   客户端一次重启 ~60 秒（资源加载 + 世界加载 + 渲染），验证一轮要挂几分钟；
 *   而且单人世界里服务端 tick 和玩家客户端同一个 JVM，决策机一忙就变成玩家的操作延迟。
 *   专用服没有渲染、启动快、可以连续跑 —— 而且假玩家本来就在服务端。
 *
 * 为什么不用官方源：
 *   maven.neoforged.net 在本机直连超时（2026-11-29 实测 http=000）。
 *   BMCLAPI 镜像可用（302 → USTC），installer 自带 `--mirror`，所以走镜像。
 *
 * 用法：
 *   node tools/setup-testserver.mjs                    # 装到 .data/testserver（默认，本地盘）
 *   node tools/setup-testserver.mjs --dir P:\MC_DSH_SERVER   # 装到 NAS 共享盘
 *   node tools/setup-testserver.mjs --force            # 重装（保留 already-installed 的 libraries）
 *   node tools/setup-testserver.mjs --offline          # 不联网（要求 libraries 已 seed 全）
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')

const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVA = path.join(JDK, 'bin', 'java.exe')
const MC_LIB = 'F:\\SAK\\.minecraft\\libraries'

const NF = '21.1.267'
const MIRROR = 'https://bmclapi2.bangbang93.com/maven'
const INSTALLER_URL = `${MIRROR}/net/neoforged/neoforge/${NF}/neoforge-${NF}-installer.jar`

const SERVER_PORT = 25666
const RCON_PORT = 25675

/* ------------------------------------------------------------------ utils --- */

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const DIR = path.resolve(String(arg('dir', path.join(ROOT, '.data', 'testserver'))))
const FORCE = Boolean(arg('force', false))
const OFFLINE = Boolean(arg('offline', false))
const INSTALLER = path.join(DIR, 'installer', `neoforge-${NF}-installer.jar`)
const LOG = path.join(DIR, 'install.log')

function log(...a) {
  console.log('[setup-testserver]', ...a)
}

function run(cmd, args, opts = {}) {
  const r = spawnSync(cmd, args, { encoding: 'utf8', windowsHide: true, ...opts })
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') }
}

/** 用 curl 下载（Node fetch 不信任本机反代证书，见 skill network-and-waf） */
function download(url, dest) {
  fs.mkdirSync(path.dirname(dest), { recursive: true })
  log('下载', url)
  const r = spawnSync('curl.exe', ['-sSL', '--max-time', '300', '-o', dest, url], {
    encoding: 'utf8',
    windowsHide: true,
  })
  if (r.status !== 0 || !fs.existsSync(dest) || fs.statSync(dest).size < 1024) {
    throw new Error(`下载失败：${url}（curl ${r.status}）`)
  }
  log('已下载', path.basename(dest), (fs.statSync(dest).size / 1e6).toFixed(2) + 'MB')
}

/** 递归复制目录（只补缺失文件，不覆盖） */
function copyMissing(src, dst) {
  if (!fs.existsSync(src)) return 0
  let n = 0
  for (const e of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, e.name)
    const d = path.join(dst, e.name)
    if (e.isDirectory()) {
      // natives 是客户端的，专用服不需要
      if (e.name === 'natives-windows' || e.name === 'lwjgl' || /-natives-/.test(e.name)) continue
      n += copyMissing(s, d)
    } else {
      if (fs.existsSync(d)) continue
      fs.mkdirSync(path.dirname(d), { recursive: true })
      fs.copyFileSync(s, d)
      n++
    }
  }
  return n
}

function writeText(p, text) {
  fs.mkdirSync(path.dirname(p), { recursive: true })
  fs.writeFileSync(p, text, 'utf8')
}

/* --------------------------------------------------------------- 安装步骤 --- */

function stepDownload() {
  if (fs.existsSync(INSTALLER) && fs.statSync(INSTALLER).size > 1e6 && !FORCE) {
    log('installer 已存在，跳过下载')
    return
  }
  if (OFFLINE) throw new Error('--offline 但 installer 不存在：' + INSTALLER)
  download(INSTALLER_URL, INSTALLER)
}

function stepSeedLibs() {
  // installer 会从 maven.neoforged.net 拉库，而那个源在本机不通。
  // 本机 .minecraft/libraries 里已经有同一版本的 NeoForge 全套依赖 → 先 seed 进去，
  // installer 发现文件在就直接跳过下载。
  const dst = path.join(DIR, 'libraries')
  fs.mkdirSync(dst, { recursive: true })
  log('seed libraries（从', MC_LIB, '复制缺失文件）…')
  const n = copyMissing(MC_LIB, dst)
  log('seed 完成，新增', n, '个文件')
}

function stepInstall() {
  const winArgs = path.join(DIR, 'libraries', 'net', 'neoforged', 'neoforge', NF, 'win_args.txt')
  if (!FORCE && fs.existsSync(path.join(DIR, 'run.bat')) && fs.existsSync(winArgs)) {
    log('已安装（run.bat + win_args.txt 都在），跳过 installer')
    return
  }
  fs.mkdirSync(DIR, { recursive: true })
  const args = ['-jar', INSTALLER, '--installServer', DIR]
  if (!OFFLINE) args.push('--mirror', MIRROR)
  log('运行 installer：java', args.join(' '))
  const r = run(JAVA, args, { cwd: DIR })
  writeText(LOG, r.out)
  if (r.code !== 0) {
    console.error(r.out.split(/\r?\n/).slice(-40).join('\n'))
    throw new Error('installer 失败（退出码 ' + r.code + '），完整日志：' + LOG)
  }
}

function stepConfig() {
  // eula
  writeText(path.join(DIR, 'eula.txt'), 'eula=true\n')
  // 随机 RCON 密码（不进版本库）
  let pass = ''
  try {
    pass = fs.readFileSync(path.join(DIR, 'rcon.txt'), 'utf8').trim()
  } catch {}
  if (!pass) {
    pass = Array.from({ length: 24 }, () => 'abcdefghijkmnpqrstuvwxyz23456789'[Math.floor(Math.random() * 32)]).join('')
    writeText(path.join(DIR, 'rcon.txt'), pass + '\n')
  }
  const props = [
    'online-mode=false',
    'enforce-secure-profile=false',
    'level-type=minecraft\\:flat',
    // 固定超平坦层（不写会被 DedicatedServerProperties 报 No key layers）
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],"biome":"minecraft:plains"}',
    'level-name=testworld',
    'level-seed=20261129',
    'server-port=' + SERVER_PORT,
    'server-ip=127.0.0.1',
    'spawn-protection=0',
    'max-tick-time=-1',
    'view-distance=6',
    'simulation-distance=6',
    'enable-rcon=true',
    'rcon.port=' + RCON_PORT,
    'rcon.password=' + pass,
    'broadcast-rcon-to-ops=false',
    'motd=DSH test server',
    'allow-nether=false',
    'generate-structures=false',
  ].join('\n')
  writeText(path.join(DIR, 'server.properties'), props + '\n')
}

function stepJvmArgs() {
  // NeoForge 的 run.bat 会吃 user_jvm_args.txt；-D 参数必须在这里给
  const content = [
    '-Xmx1536M',
    '-Xms512M',
    '-Djava.net.preferIPv4Stack=true',
    // 日志统一 UTF-8：Windows 默认码页会把中文写成 GBK，e2e/文档里全是乱码
    '-Dfile.encoding=UTF-8',
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    // 只有 autoSpawn 为真，mod 的服务端半边才算"这是机器人进程"（Config.ACTIVE）
    '-Ddshmc.autoSpawn=true',
    '-Ddshmc.fakeName=Sakura',
    '-Ddshmc.brain=true',
    '-Ddshmc.dumpDecisions=true',
  ].join('\n')
  writeText(path.join(DIR, 'user_jvm_args.txt'), content + '\n')
}

function stepMods() {
  const mods = path.join(DIR, 'mods')
  fs.mkdirSync(mods, { recursive: true })
  // 全局只允许一份 dshmc jar（同 modid 两份 = 事件重复注册）
  for (const f of fs.readdirSync(mods)) {
    if (/^dshmc-bridge-.*\.jar$/.test(f)) fs.rmSync(path.join(mods, f))
  }
  const built = path.join(ROOT, 'mc-mod', 'build.jar')
  if (!fs.existsSync(built)) {
    log('⚠️ 还没有 mc-mod/build.jar，先跳过部署（build 后重新跑一次本脚本即可）')
    return
  }
  const ver = /VERSION\s*=\s*"([^"]+)"/.exec(
    fs.readFileSync(path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'bridge', 'Config.java'), 'utf8'),
  )?.[1]
  const dst = path.join(mods, `dshmc-bridge-${ver}.jar`)
  fs.copyFileSync(built, dst)
  log('已部署 mod:', path.basename(dst))
}

function stepSummary() {
  log('目录:', DIR)
  log('游戏端口:', SERVER_PORT, ' RCON 端口:', RCON_PORT, ' 密码在 rcon.txt')
  log('下一步: node tools/testserver.mjs start')
}

/* ------------------------------------------------------------------ main --- */

try {
  fs.mkdirSync(DIR, { recursive: true })
  stepDownload()
  stepSeedLibs()
  stepInstall()
  stepConfig()
  stepJvmArgs()
  stepMods()
  stepSummary()
  log('✅ 完成')
} catch (e) {
  console.error('❌', e.message || e)
  process.exit(1)
}
