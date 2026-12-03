// launch-client.mjs — 绕过 PCL 直接启动一个 NeoForge 客户端
//
// 为什么需要它：PCL2 在「补全文件」阶段会尝试下载 Linux/macOS 的原生库（版本 JSON
// 里没有平台规则），国内源不通就卡死。这个脚本按版本 JSON 自带的启动参数原样复现，
// 只取 Windows 需要的库，natives 自己从 LWJGL 包里解压。
//
// 用法：
//   node tools/launch-client.mjs [--username Sakura] [--server 127.0.0.1:25565]
//
// 注意：这是**离线**登录（accessToken=0）。局域网世界的服务器是 offline-mode，够用。
// 要真正走 LittleSkin 的 Yggdrasil 认证，需要 authlib-injector 拿到真 token。

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import crypto from 'node:crypto'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'

/** 本文件所在目录（tools/）—— 以前没定义，热重载那几行用到时才会炸 */
const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.resolve(HERE, '..')

const MC = 'F:\\SAK\\.minecraft'
const LIB = path.join(MC, 'libraries')
const VER = '1.21.1-NeoForge_21.1.267'
const VER_DIR = path.join(MC, 'versions', VER)
const JAVA = 'F:\\Program Files\\Java\\jdk-21.0.12\\bin\\javaw.exe'

/* ------------------------------------------------------------------ 参数 --- */

function arg(name, fallback) {
  const i = process.argv.indexOf('--' + name)
  if (i < 0) return fallback
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

let USERNAME = String(arg('username', 'Sakura'))
const SERVER = String(arg('server', ''))
const MEM_MB = Number(arg('mem', 3072))

/* ------------------------------------------------ 从 PCL 的 bat 继承认证 --- */

/**
 * 为什么需要这个：PCL 生成的启动脚本里带着 **authlib-injector + LittleSkin 的真
 * UUID / accessToken / prefetched 元数据**。自己拼离线 UUID + token=0 启动时，
 * 游戏是"盗版身份"，CustomSkinLoader 按 UUID 查不到皮肤，服务器端也认不出是同一人。
 *
 * 用法：--bat "F:\SAK\1.21.1-NeoForge_21.1.267.bat"
 * 只继承两类东西，避免和本脚本自己拼的 classpath / 模块路径冲突：
 *   · JVM：-javaagent:* 和 -Dauthlibinjector.*
 *   · 游戏：--uuid / --accessToken / --userType / --versionType
 */
const BAT = String(arg('bat', ''))

/** 按 Windows 命令行规则粗略切词（只处理双引号，够用） */
function tokenizeCmd(s) {
  const out = []
  let cur = ''
  let inQ = false
  for (const c of s) {
    if (c === '"') {
      inQ = !inQ
      continue
    }
    if (!inQ && (c === ' ' || c === '\t')) {
      if (cur) {
        out.push(cur)
        cur = ''
      }
      continue
    }
    cur += c
  }
  if (cur) out.push(cur)
  return out
}

let batJvmExtras = []
const batAuth = {}
const ACCOUNT = String(arg('account', ''))
const YGG_FILE = path.join(ROOT, '.data', 'yggdrasil', 'accounts.json')
if (ACCOUNT) {
  try {
    const all = JSON.parse(fs.readFileSync(YGG_FILE, 'utf8'))
    const a = all.accounts?.[ACCOUNT]
    if (!a) throw new Error('账号不存在：' + ACCOUNT)
    batAuth.uuid = a.selectedProfile?.id || batAuth.uuid
    batAuth.accessToken = a.accessToken || batAuth.accessToken
    batAuth.userType = 'mojang'
    USERNAME = a.selectedProfile?.name || USERNAME
    console.log(`使用 Yggdrasil 账号 ${ACCOUNT}: ${USERNAME}`)
  } catch (e) {
    console.error('读取 --account 失败：', e.message)
    process.exit(1)
  }
}

if (BAT) {
  try {
    const txt = fs.readFileSync(BAT, 'utf8')
    const line = txt.split(/\r?\n/).find((l) => l.includes('java.exe') && l.includes('-javaagent')) || ''
    const toks = tokenizeCmd(line)
    // JVM 侧：只要 javaagent 和 authlib 相关，别的一概不要
    batJvmExtras = toks.filter((t) => t.startsWith('-javaagent:') || t.startsWith('-Dauthlibinjector'))
    // 游戏侧：认证参数
    for (let i = 0; i < toks.length - 1; i += 1) {
      const k = toks[i]
      if (k === '--uuid') batAuth.uuid = toks[i + 1]
      else if (k === '--accessToken') batAuth.accessToken = toks[i + 1]
      else if (k === '--userType') batAuth.userType = toks[i + 1]
      else if (k === '--versionType') batAuth.versionType = toks[i + 1]
    }
    console.log(
      `从 bat 继承：javaagent ${batJvmExtras.filter((a) => a.startsWith('-javaagent')).length} 个，` +
        `uuid=${batAuth.uuid ? batAuth.uuid.slice(0, 8) + '…' : '无'}，` +
        `token=${batAuth.accessToken ? '有' : '无'}`,
    )
  } catch (e) {
    console.warn('读取 bat 失败，退回离线登录：', (e && e.message) || e)
  }
}

/* ------------------------------------------------------------ 版本与类路径 --- */

const verJson = JSON.parse(fs.readFileSync(path.join(VER_DIR, `${VER}.json`), 'utf8'))

/** 判断一条带 rules 的条目在当前平台是否启用 */
function rulesAllow(entry) {
  if (!entry.rules) return true
  let allow = false
  for (const r of entry.rules) {
    const osOk = !r.os || (r.os.name === 'windows' && (!r.os.arch || r.os.arch === 'x86_64'))
    const featOk = !r.features
    if (!osOk || !featOk) continue
    if (r.action === 'allow') allow = true
    else if (r.action === 'disallow') allow = false
  }
  return allow
}

function coordToPath(coord) {
  const p = String(coord).split(':')
  const [g, a, ver] = p
  const cls = p.length >= 4 ? p[3] : ''
  const file = cls ? `${a}-${ver}-${cls}.jar` : `${a}-${ver}.jar`
  return path.join(LIB, ...g.split('.'), a, ver, file)
}

// 只取 Windows 相关、且文件存在的库；排除 native 分类（那些走解压）
const libJars = []
const nativeJars = []
let skipped = 0
for (const lib of verJson.libraries || []) {
  if (!rulesAllow(lib)) continue
  const cls = String(lib.name).split(':')[3] || ''
  const p = coordToPath(lib.name)
  if (!fs.existsSync(p)) {
    skipped++
    continue
  }
  // 只要 x64 windows 的 natives；arm64/x86 的混进来反而可能加载错架构
  if (cls === 'natives-windows') nativeJars.push(p)
  else libJars.push(p)
}
console.log(`库：${libJars.length} 个普通 + ${nativeJars.length} 个 Windows natives（缺 ${skipped}）`)

// 🔴 必须去重：NeoForge 的合并 JSON 会把某些库列两次（如 gson），
//    重复项会让 securejarhandler 抛 "Duplicate key ... jar" 然后直接崩。
{
  const seen = new Set()
  const uniq = []
  for (const p of libJars) {
    const k = p.toLowerCase()
    if (seen.has(k)) continue
    seen.add(k)
    uniq.push(p)
  }
  if (uniq.length !== libJars.length) {
    console.log(`去掉重复库 ${libJars.length - uniq.length} 个`)
    libJars.length = 0
    libJars.push(...uniq)
  }
}

/* --------------------------------------------------------------- natives --- */

const NATIVES_RAW = path.join(os.tmpdir(), 'dshmc-natives-raw')
const NATIVES = path.join(os.tmpdir(), 'dshmc-natives')
for (const d of [NATIVES_RAW, NATIVES]) fs.rmSync(d, { recursive: true, force: true })
fs.mkdirSync(NATIVES_RAW, { recursive: true })
fs.mkdirSync(NATIVES, { recursive: true })

const { execFileSync } = await import('node:child_process')
const JAR = 'F:\\Program Files\\Java\\jdk-21.0.12\\bin\\jar.exe'
for (const nj of nativeJars) {
  try {
    // 注意：jar 的 --extract 只解到**当前工作目录**，不支持 -C（那是 --create 才有的）
    execFileSync(JAR, ['--extract', '--file', nj], { stdio: 'ignore', cwd: NATIVES_RAW })
  } catch (e) {
    console.warn('解压 natives 失败:', path.basename(nj), e.message)
  }
}

// LWJGL 的 natives jar 把 dll 放在 windows/x64/... 子目录里，
// 但 -Djava.library.path 只认目录下的文件名，所以拍平一份出来。
function flattenDlls(dir, out) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name)
    if (e.isDirectory()) flattenDlls(p, out)
    else if (e.name.toLowerCase().endsWith('.dll')) out.push(p)
  }
  return out
}
const dllPaths = flattenDlls(NATIVES_RAW, [])
for (const d of dllPaths) {
  fs.copyFileSync(d, path.join(NATIVES, path.basename(d)))
}
console.log(`natives：解压 ${nativeJars.length} 个包，拍平 ${dllPaths.length} 个 dll → ${NATIVES}`)

/* ------------------------------------------------------------------ 认证 --- */

// 🔴 不再自己算离线 UUID。
//    之前用 `OfflinePlayer:<name>` 的 MD5 硬塞 --uuid，它和 LittleSkin 的真实 UUID
//    对不上，CustomSkinLoader 按 UUID 查皮肤就查不到（于是显示默认 Steve/Alex）。
//    现在默认**不传 --uuid**，由游戏按用户名自己推导；要指定真 UUID 用 --uuid <值>。

/* ---------------------------------------------------------- 替换占位符 --- */

const subs = {
  natives_directory: NATIVES,
  classpath: libJars.join(';'),
  library_directory: LIB,
  classpath_separator: ';',
  version_name: VER,
  // 🔴 用**版本目录**当游戏目录（PCL 的「版本隔离」）：mods 在 version/mods 下，
  //    而且存档、设置、日志都和第二客户端之外的实例互不干扰。
  game_directory: VER_DIR,
  assets_root: path.join(MC, 'assets'),
  assets_index_name: verJson.assetIndex?.id || '17',
  auth_player_name: USERNAME,
  // 有 bat 就用它的真 UUID / 真 token；没有才留空（由游戏按用户名推导）
  auth_uuid: String(batAuth.uuid || arg('uuid', '')),
  auth_access_token: String(batAuth.accessToken || '0'),
  clientid: '',
  auth_xuid: '',
  user_type: String(batAuth.userType || 'legacy'),
  version_type: String(batAuth.versionType || 'release'),
  launcher_name: 'dsh',
  launcher_version: '1.0',
}

function expand(v) {
  return String(v).replace(/\$\{([a-z_]+)\}/gi, (m, k) => (k in subs ? subs[k] : m))
}

/** 把 jvm/game 条目（字符串或 {rules,value}）展开成参数数组 */
function expandArgs(list) {
  const out = []
  for (const item of list || []) {
    if (typeof item === 'string') {
      out.push(expand(item))
      continue
    }
    if (item && typeof item === 'object' && 'value' in item) {
      if (!rulesAllow(item)) continue
      const vals = Array.isArray(item.value) ? item.value : [item.value]
      for (const v of vals) out.push(expand(v))
    }
  }
  return out
}

const jvmArgs = expandArgs(verJson.arguments?.jvm)
const gameArgs = expandArgs(verJson.arguments?.game)

// auth_uuid 为空时把 `--uuid` 连同它的空值一起删掉，别给游戏塞空串
if (!subs.auth_uuid) {
  for (let i = gameArgs.length - 1; i >= 0; i--) {
    if (gameArgs[i] === '--uuid') gameArgs.splice(i, 2)
  }
}

// 自动进服：MC 支持 --quickPlayMultiplayer，启动后直接连这个地址
if (SERVER) {
  gameArgs.push('--quickPlayMultiplayer', SERVER)
  console.log('会自动进入服务器:', SERVER)
}

// 自动打开单人世界：用来测试「内置服务端」相关功能（ServerStartedEvent 等）
const WORLD = arg('world', '')
if (WORLD) {
  gameArgs.push('--quickPlaySingleplayer', String(WORLD))
  console.log('会自动打开单人世界:', WORLD)
}

// 内存与窗口
/** 热重载 agent（可选）：存在才挂 */
const HOTSWAP_JAR = fs.existsSync(path.join(HERE, 'hotswap', 'hotswap-agent.jar'))
  ? path.join(HERE, 'hotswap', 'hotswap-agent.jar')
  : ''

/**
 * 🔴 编译输出目录**必须给 agent 一个纯 ASCII 路径**。
 *
 *    工程在 `E:\工程文件\...`，JVM 解码命令行参数时按 ANSI 代码页走，
 *    agent 收到的就是这样：`E:\?��?????\MC_DSH\mc-mod\out` → "目录不存在"。
 *
 *    办法：在 %TEMP%（纯 ASCII）建一个 junction 指向真实目录。
 *    junction 不需要管理员权限，也不需要复制文件。
 */
let HOTSWAP_CLASSES = ''
if (HOTSWAP_JAR) {
  HOTSWAP_CLASSES = path.join(os.tmpdir(), 'dshmc-classes')
}

/**
 * 建/复用 junction，返回 ASCII 路径；失败返回空串（不挂 agent，不影响启动）。
 */
function ensureAsciiLink(target) {
  const link = path.join(os.tmpdir(), 'dshmc-classes')
  try {
    if (fs.existsSync(link)) {
      // 已存在且指向同一目标就直接用
      try {
        if (fs.realpathSync(link).toLowerCase() === fs.realpathSync(target).toLowerCase()) return link
      } catch {
        /* 坏链，重建 */
      }
      spawnSyncSafe('cmd', ['/c', 'rmdir', link])
    }
    if (!fs.existsSync(target)) return ''
    spawnSyncSafe('cmd', ['/c', 'mklink', '/J', link, target])
    return fs.existsSync(link) ? link : ''
  } catch {
    return ''
  }
}

function spawnSyncSafe(cmd, args) {
  try {
    const r = spawnSync(cmd, args, { encoding: 'utf8', windowsHide: true })
    return r.status === 0
  } catch {
    return false
  }
}

const finalJvm = [
  `-Xmx${MEM_MB}M`,
  `-Xms512M`,
  // 🔴 强制 IPv4：Mojang 的 sessionserver / minecraftservices 有 AAAA 记录，
  //    Java 默认优先 IPv6，而本机 IPv6 路由不通 → 认证/公钥/皮肤全部"连接超时"。
  //    curl 会自动回落 IPv4 所以看起来正常，Java 不会。
  '-Djava.net.preferIPv4Stack=true',
  // CustomSkinLoader 15.1 在 1.21.1 上改了 SkinManager 但没改出字节码，会抛异常崩游戏。
  // 它自己的报错信息里给了这个开关。
  '-Dcustomskinloader.ignorePatchFailure=true',
  // 🔴 --dormant：完全复现"玩家自己的客户端"——不带任何 bot 开关，mod 应当休眠。
  //    用来验证"装上但什么都不做"，而不是靠推理。
  ...(arg('dormant', false) ? [] : [
  // 🔴 单人世界里窗口失焦会 "Saving and pausing game..."，整个世界停止 tick，
  //    她（服务端假玩家）也跟着冻住。mod 读到这个开关才会强制取消暂停。
  //    注意：它**只**在已经暂停时才会解除暂停，你正常操作时它是空操作。
  '-Ddshmc.keepRunning=true',
  // 🔴 客户端半边（观察/上报/驱动**本地玩家**）默认**关掉**（2026-11-29）。
  //    假玩家搬到服务端以后，客户端这半边只剩副作用：每 tick 跑十个子系统、
  //    自己打怪、自己开界面、自己设按键 —— 会在你操作时抢手。
  //    只有还需要 DSH 插件直接驱动这个客户端时才加 --client-bot。
  ...(arg('client-bot', false) ? ['-Ddshmc.clientBot=true'] : []),
  // 进世界自动生成假玩家（她应该本来就在）
  '-Ddshmc.autoSpawn=true',
  // 🔴 假玩家名字必须和玩家账号不同，否则你自己进不来（此名称已被占用）
  "-Ddshmc.fakeName=Sakura",
  // 但皮肤仍然借玩家账号的（名字与身份是两回事）
  "-Ddshmc.skinFrom=" + USERNAME,
  ]),

  // 开决策机（--brain 才加，默认关）
  ...(arg('brain', false) ? ['-Ddshmc.brain=true', '-Ddshmc.dumpDecisions=true'] : []),
  // 真人视线采集（--record-look）：写 %TEMP%\\dshmc-look.jsonl，给 tools/look-stats.mjs 用
  ...(arg('record-look', false) ? ['-Ddshmc.recordLook=true'] : []),
  // 从 PCL 的 bat 继承的 authlib-injector（真 LittleSkin 身份 + 皮肤）
  ...batJvmExtras,
  // 🔴 热重载：改完 mod 代码不用重启游戏（原来一轮 1.5 分钟）。
  //    · AllowRedefinitionToAddDeleteMethods 让原版 HotSpot 支持**增删方法**
  //      （加字段/改继承仍要重启，那种才需要 JBR/Remold）
  //    · -javaagent 指向自己写的小 agent，它盯 mc-mod/out 里的 .class 变化并 redefine
  //    先跑 node tools/build-hotswap.mjs 生成 jar；不存在就静默跳过（不影响启动）。
  '-XX:+AllowRedefinitionToAddDeleteMethods',
  ...(HOTSWAP_JAR ? [`-javaagent:${HOTSWAP_JAR}=${HOTSWAP_CLASSES}`] : []),
  ...jvmArgs.filter((a) => !a.startsWith('-Xmx') && !a.startsWith('-Xms')),
]

// 去掉可能在 classpath 里的 bootstraplauncher / securejarhandler（它们走 -p 模块路径）
// 实际上 NeoForge 要求它们同时在 classpath 会被 ignoreList 处理，这里保持原样。

const javaExe = fs.existsSync(JAVA) ? JAVA : 'javaw'
console.log('\n=== 启动 ===')
console.log('user:', USERNAME, ' uuid:', subs.auth_uuid)
console.log('java:', javaExe, `-Xmx${MEM_MB}M`)
console.log('main:', verJson.mainClass)
// 🔴 accessToken 是密钥，日志里必须打码（这个日志会被反复读）
const redactedArgs = gameArgs.map((a, i) =>
  gameArgs[i - 1] === '--accessToken' ? (a && a !== '0' ? '<已隐藏>' : a) : a,
)
console.log('game args:', redactedArgs.join(' '))

const logFile = path.join(os.tmpdir(), 'dshmc-client.log')

if (arg('dry', false)) {
  console.log('\n(dry run，不启动)')
  console.log('classpath 长度:', subs.classpath.length)
  process.exit(0)
}

const out = fs.openSync(logFile, 'a')

/**
 * 🔴 为什么不用 spawn(detached) 完事：
 *    DSH 在 Windows 上把工具调用放进一个 Job Object。Job 的默认行为是
 *    "父进程退出 → 整个 job 里的进程全部终止"，所以 detached+unref 也没用 ——
 *    关掉 DSH，Minecraft 跟着死（用户实测过好几次，等于白启动）。
 *
 *    绕开的办法：把整条 java 命令写成一个临时 .bat，
 *    再用 PowerShell 的 Start-Process 拉起来。Start-Process 走的是
 *    ShellExecute 那条路，新进程不继承当前 job。
 */
const bat = path.join(os.tmpdir(), 'dshmc-launch.bat')
const q = (s) => (/[\s"&<>|^]/.test(String(s)) ? `"${String(s).replace(/"/g, '""')}"` : String(s))
const cmdline = [javaExe, ...finalJvm, verJson.mainClass, ...gameArgs].map(q).join(' ')
const batBody = [
  '@echo off',
  'chcp 65001 >nul',
  `cd /d ${q(MC)}`,
  `${cmdline} >> ${q(logFile)} 2>&1`,
].join('\r\n')
fs.writeFileSync(bat, batBody, 'utf8')

const psScript = `Start-Process -FilePath '${bat.replace(/'/g, "''")}' -WindowStyle Hidden`
const ps = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', psScript], {
  stdio: 'ignore',
  windowsHide: true,
})
await new Promise((res) => ps.on('exit', res))

console.log('\n已启动（已脱离 DSH 的进程树）')
console.log('启动脚本:', bat)
console.log('客户端日志:', logFile)
if (SERVER) console.log(`进游戏后手动连：${SERVER}`)
