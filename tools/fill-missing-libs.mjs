// fill-missing-libs.mjs — 补齐 version JSON 声明但本地缺失的库
//
// 为什么需要它：PCL2 启动时的「补全文件」会把版本 JSON 里**所有**库都当作必需，
// 包括 Linux / macOS 的原生库（这份 JSON 没写平台 rules）。它从国外 maven 拉
// 这些包，国内基本卡死，于是永远停在 65%。
//
// 这个脚本从阿里云镜像把这些文件补到本机，PCL 校验就能过。
//
// 用法：node tools/fill-missing-libs.mjs [--dry]

import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'

const MC = 'F:\\SAK\\.minecraft'
const LIB = path.join(MC, 'libraries')
const VER = '1.21.1-NeoForge_21.1.267'
const VER_DIR = path.join(MC, 'versions', VER)

const DRY = process.argv.includes('--dry')

const MIRRORS = [
  'https://maven.aliyun.com/repository/public',
  'https://maven.aliyun.com/repository/central',
  'https://repo1.maven.org/maven2',
]

function coordToRelative(coord) {
  const p = String(coord).split(':')
  const [g, a, ver] = p
  const cls = p.length >= 4 ? p[3] : ''
  const file = cls ? `${a}-${ver}-${cls}.jar` : `${a}-${ver}.jar`
  return { rel: path.join(...g.split('.'), a, ver, file), url: `${g.replace(/\./g, '/')}/${a}/${ver}/${file}` }
}

function sha1Of(file) {
  return crypto.createHash('sha1').update(fs.readFileSync(file)).digest('hex')
}

async function download(url, dest) {
  const r = await fetch(url, { signal: AbortSignal.timeout(20000) })
  if (!r.ok) throw new Error('HTTP ' + r.status)
  const buf = Buffer.from(await r.arrayBuffer())
  if (buf.length < 100) throw new Error('文件太小: ' + buf.length)
  const tmp = dest + '.part'
  fs.mkdirSync(path.dirname(dest), { recursive: true })
  fs.writeFileSync(tmp, buf)
  fs.renameSync(tmp, dest)
  return buf.length
}

const verJson = JSON.parse(fs.readFileSync(path.join(VER_DIR, `${VER}.json`), 'utf8'))

const missing = []
for (const lib of verJson.libraries || []) {
  const { rel } = coordToRelative(lib.name)
  const p = path.join(LIB, rel)
  if (!fs.existsSync(p)) missing.push({ name: lib.name, p, rel, dl: lib.downloads?.artifact })
}

console.log(`缺失 ${missing.length} 个库${DRY ? '（dry run）' : ''}`)
if (!missing.length) process.exit(0)

let ok = 0
let failed = []

for (const m of missing) {
  if (DRY) {
    console.log(`  会下载 ${m.name}`)
    continue
  }
  const { url } = coordToRelative(m.name)
  let done = false
  for (const base of MIRRORS) {
    try {
      const size = await download(`${base}/${url}`, m.p)
      // 有 sha1 就校验（NeoForge 的合并 JSON 里通常带）
      if (m.dl?.sha1) {
        const got = sha1Of(m.p)
        if (got !== m.dl.sha1) {
          fs.rmSync(m.p, { force: true })
          throw new Error(`sha1 不符（期望 ${m.dl.sha1.slice(0, 8)}，得到 ${got.slice(0, 8)}）`)
        }
      }
      console.log(`  ✅ ${m.name}  ${(size / 1024).toFixed(0)} KB  ← ${base.includes('aliyun') ? 'aliyun' : 'maven-central'}`)
      ok++
      done = true
      break
    } catch (e) {
      // 换下一个镜像
      if (base === MIRRORS[MIRRORS.length - 1]) {
        console.log(`  ❌ ${m.name}: ${e.message}`)
        failed.push(m.name)
      }
    }
  }
  if (!done && !failed.includes(m.name)) failed.push(m.name)
}

if (!DRY) {
  console.log(`\n完成：成功 ${ok}，失败 ${failed.length}`)
  if (failed.length) {
    console.log('失败清单：')
    failed.forEach((f) => console.log('  ' + f))
    process.exitCode = 1
  }
}
