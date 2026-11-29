#!/usr/bin/env node
/**
 * 给已安装的 minecraft-data 补 Minecraft Java 26.3（协议 777）。
 *
 * 为什么需要：
 *   npm 上 minecraft-data 最新版（3.119.0）的 dataPaths 只到 26.1（协议 775），
 *   但 data/pc/common/protocolVersions.json 里**已经有** 26.3=777 这一行 ——
 *   所以连 26.3 服时 autoVersion 能解析出 26.3，紧接着 data['pc']['26.3'] 是 undefined，
 *   报 `unsupported protocol version: 26.3`。
 *
 * 补什么：
 *   data/pc/26.2/*            19 个文件（26.2 新增 31 个 cinnabar/sulfur 物品，**不能直接用 26.1 的**）
 *   data/pc/26.3/protocol.json + version.json（协议 777；26.3 只改协议，方块/物品沿用 26.2）
 *   data/dataPaths.json       加 pc["26.2"] / pc["26.3"]
 *   data.js                   加 '26.2' / '26.3' 两个 getter 块
 *   minecraft-protocol/src/version.js  supportedVersions 加 26.2 / 26.3
 *
 * 数据来源（都钉了 commit，不跟 master 漂移）：
 *   26.2 数据  PrismarineJS/minecraft-data@pc_26_2
 *   26.3 协议  PR #1346 head（在 pc_26_3 之上修了 team 包参数顺序）
 *              https://github.com/PrismarineJS/minecraft-data/pull/1346
 *
 * 用法：
 *   node patch-mcdata-26.3.mjs                     # 默认桌面 profile
 *   node patch-mcdata-26.3.mjs --profile web
 *   node patch-mcdata-26.3.mjs --profile-dir "C:/x/.dsh/profiles/desktop"
 *   node patch-mcdata-26.3.mjs --verify            # 只验证，不动文件
 *   node patch-mcdata-26.3.mjs --restore           # 从 .bak-26.3 还原
 *
 * 改的是 node_modules 里的第三方包 → 重装/升级依赖会被冲掉，重跑一次即可。
 */
import { readFileSync, writeFileSync, mkdirSync, existsSync, copyFileSync, rmSync } from 'node:fs'
import { join, dirname } from 'node:path'
import { createRequire } from 'node:module'

const SHA_26_2 = 'pc_26_2'
const SHA_26_3 = '1c002157e21ad9cf1d10c4f1ea69ce19730f2c91' // PR #1346 head
const RAW = (ref, path) => `https://raw.githubusercontent.com/PrismarineJS/minecraft-data/${ref}/${path}`
const BAK = '.bak-26.3'

const argv = process.argv.slice(2)
const flag = (n) => argv.includes(n)
const opt = (n, dflt) => {
  const i = argv.indexOf(n)
  return i >= 0 && argv[i + 1] ? argv[i + 1] : dflt
}

const profileDir = opt('--profile-dir', join(
  process.env.USERPROFILE ?? process.env.HOME ?? '.',
  '.dsh', 'profiles', opt('--profile', 'desktop')
))
const mdDir = join(profileDir, 'node_modules', 'minecraft-data')
const nmpDir = join(profileDir, 'node_modules', 'minecraft-protocol')

if (!existsSync(join(mdDir, 'data.js'))) {
  console.error(`找不到 minecraft-data：${mdDir}`)
  process.exit(2)
}

const dataJson = () => join(mdDir, 'minecraft-data', 'data', 'dataPaths.json')
const dataJs = () => join(mdDir, 'data.js')
const nmpVer = () => join(nmpDir, 'src', 'version.js')

/* ── 还原 ─────────────────────────────────────────────────────────────── */
if (flag('--restore')) {
  let n = 0
  for (const f of [dataJson(), dataJs(), nmpVer()]) {
    if (existsSync(f + BAK)) { copyFileSync(f + BAK, f); n++; console.log('还原', f) }
  }
  for (const d of ['26.2', '26.3']) {
    const p = join(mdDir, 'minecraft-data', 'data', 'pc', d)
    if (existsSync(p)) { rmSync(p, { recursive: true, force: true }); console.log('删除', p) }
  }
  console.log(n ? '完成。' : '没有备份可还原。')
  process.exit(0)
}

/* ── 验证 ─────────────────────────────────────────────────────────────── */
function verify () {
  const require = createRequire(join(mdDir, 'index.js'))
  // 清掉可能的缓存（同一进程里只跑一次，这里只是保险）
  const mc = require(mdDir)
  const out = []
  const d3 = mc('26.3')
  if (!d3) { out.push('❌ minecraft-data("26.3") 返回 null'); }
  else {
    out.push(`version: ${d3.version.minecraftVersion} / protocol ${d3.version.version}`)
    out.push(`items: ${d3.itemsArray?.length ?? '?'}  blocks: ${d3.blocksArray?.length ?? '?'}`)
    out.push(`cinnabar 在物品表里: ${Boolean(d3.itemsByName?.cinnabar)}`)
    out.push(`protocol.play 存在: ${Boolean(d3.protocol?.play)}`)
  }
  const post = mc.postNettyVersionsByProtocolVersion?.pc?.[777]
  out.push(`777 → ${post ? post.map((x) => x.minecraftVersion).join(',') : '（缺）'}`)
  const ok = Boolean(d3) && d3.version.version === 777 && Boolean(d3.itemsByName?.cinnabar)
  console.log(out.join('\n'))
  console.log(ok ? '✅ 26.3 数据可用' : '❌ 26.3 数据不完整')
  return ok
}
if (flag('--verify')) process.exit(verify() ? 0 : 1)

/* ── 下载 ─────────────────────────────────────────────────────────────── */
async function fetchBuf (url) {
  const r = await fetch(url)
  if (!r.ok) throw new Error(`${r.status} ${url}`)
  return Buffer.from(await r.arrayBuffer())
}

const PC_DIR = join(mdDir, 'minecraft-data', 'data', 'pc')
const D26_2 = ['attributes', 'biomes', 'blockCollisionShapes', 'blockLoot', 'blocks', 'commands',
  'entities', 'entityLoot', 'foods', 'items', 'language', 'loginPacket', 'materials', 'particles',
  'protocol', 'recipes', 'sounds', 'tints', 'version']

console.log(`目标：${mdDir}`)
console.log('备份 data.js / dataPaths.json / version.js → *' + BAK)
for (const f of [dataJson(), dataJs(), nmpVer()]) {
  if (existsSync(f) && !existsSync(f + BAK)) copyFileSync(f, f + BAK)
}

console.log(`\n1/4 下载 26.2 数据（${D26_2.length} 个文件，约 6 MB）…`)
mkdirSync(join(PC_DIR, '26.2'), { recursive: true })
for (const k of D26_2) {
  const buf = await fetchBuf(RAW(SHA_26_2, `data/pc/26.2/${k}.json`))
  writeFileSync(join(PC_DIR, '26.2', `${k}.json`), buf)
  process.stdout.write(`  ${k}.json ${buf.length}\n`)
}

console.log('\n2/4 下载 26.3 协议数据…')
mkdirSync(join(PC_DIR, '26.3'), { recursive: true })
for (const k of ['protocol', 'version']) {
  const buf = await fetchBuf(RAW(SHA_26_3, `data/pc/26.3/${k}.json`))
  writeFileSync(join(PC_DIR, '26.3', `${k}.json`), buf)
  process.stdout.write(`  ${k}.json ${buf.length}\n`)
}
const v3 = JSON.parse(readFileSync(join(PC_DIR, '26.3', 'version.json'), 'utf8'))
if (v3.version !== 777) throw new Error(`26.3 的协议号不是 777，是 ${v3.version} —— 别继续`)

console.log('\n3/4 改 dataPaths.json + data.js…')
const mapping26_2 = Object.fromEntries(D26_2.map((k) => [k, 'pc/26.2']))
const mapping26_3 = { ...mapping26_2, protocol: 'pc/26.3', version: 'pc/26.3' }

const dpPath = dataJson()
const dp = JSON.parse(readFileSync(dpPath, 'utf8'))
dp.pc['26.2'] = mapping26_2
dp.pc['26.3'] = mapping26_3
writeFileSync(dpPath, JSON.stringify(dp, null, 2) + '\n')

/** 按 dataPaths 的映射生成 data.js 里的一个版本块 */
function block (key, mapping) {
  const lines = [`    '${key}': {`]
  for (const [k, dir] of Object.entries(mapping)) {
    if (k === 'proto') continue
    lines.push(`      get ${k} () { return require("./minecraft-data/data/${dir}/${k}.json") },`)
  }
  lines.push(`      proto: __dirname + '/minecraft-data/data/pc/latest/proto.yml'`)
  lines.push('    }')
  return lines.join('\n')
}

/**
 * 从 `    'key': {` 起按花括号配平，删掉整段（含前面那个换行）。
 * 不用正则的惰性匹配：块里还有嵌套，正则会在第一个 `    }` 处误停。
 */
function dropBlock (text, key) {
  const head = `\n    '${key}': {`
  let i = text.indexOf(head)
  while (i >= 0) {
    let depth = 0
    let j = i + head.length - 1 // 指向那个 `{`
    for (; j < text.length; j++) {
      if (text[j] === '{') depth++
      else if (text[j] === '}' && --depth === 0) { j++; break }
    }
    // 顺带吃掉块后的逗号
    if (text[j] === ',') j++
    text = text.slice(0, i) + text.slice(j)
    i = text.indexOf(head)
  }
  return text
}

const jsPath = dataJs()
let js = readFileSync(jsPath, 'utf8')
// 幂等：先删掉上次插进去的 26.2 / 26.3 块（再补上可能被吃掉的逗号）
js = dropBlock(dropBlock(js, '26.2'), '26.3')
js = js.replace(/\n    \}\n  \},\n  'bedrock': \{/, "\n    },\n  },\n  'bedrock': {")
const marker = '\n    },\n  },\n  \'bedrock\': {'
if (!js.includes(marker)) throw new Error('data.js 结构和预期不一样，没找到 bedrock 前的锚点，停手')
js = js.replace(marker, `\n    },\n${block('26.2', mapping26_2)},\n${block('26.3', mapping26_3)}\n  },\n  'bedrock': {`)
writeFileSync(jsPath, js)

console.log('\n4/4 改 minecraft-protocol 的 supportedVersions…')
const vp = nmpVer()
if (existsSync(vp)) {
  let v = readFileSync(vp, 'utf8')
  if (!v.includes("'26.3'")) {
    v = v.replace(/(supportedVersions: \[)([\s\S]*?)(\])/, (m, a, body, c) => {
      const parts = body.split(',').map((s) => s.trim()).filter(Boolean)
      for (const add of ["'26.2'", "'26.3'"]) if (!parts.includes(add)) parts.push(add)
      return a + parts.join(', ') + c
    })
    writeFileSync(vp, v)
  }
  console.log('  ok')
} else {
  console.log('  跳过（没装 minecraft-protocol）')
}

console.log('\n—— 验证 ——')
if (!verify()) process.exit(1)
console.log('\n改的是 node_modules → 重装依赖后重跑本脚本。还原：node patch-mcdata-26.3.mjs --restore')
