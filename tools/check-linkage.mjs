#!/usr/bin/env node
/**
 * check-linkage.mjs — 联动性自检
 *
 * 解决的坑（七子麻将教训）：改了 A，依赖 A 的 B 没跟着改，**而且不会报错**，
 * 只是行为慢慢变怪，等到发现时已经很难定位。
 *
 * 这个脚本把"应该一致的东西"变成显式断言：
 *   · mod 版本号（Config.java ↔ neoforge.mods.toml）
 *   · 插件配置键（index.js 默认值 ↔ cordis.patch.yml）
 *   · 词汇表单一定义（KEY_ITEMS / TOOL_TIERS / HOSTILE）
 *   · mod ↔ 插件动作契约（Java 的 case ↔ 插件的 action 字符串）
 *   · 上行字段契约（插件读的字段 ↔ mod 实际输出的字段）
 *   · import 图无环
 *
 * 用法：node tools/check-linkage.mjs [--quiet]
 * 退出码：0 全过（可能有 WARN）；1 有 FAIL
 */

import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.resolve(process.argv[1], '..', '..')
const QUIET = process.argv.includes('--quiet')

const results = []
const pass = (name, detail = '') => results.push({ level: 'PASS', name, detail })
const warn = (name, detail = '') => results.push({ level: 'WARN', name, detail })
const fail = (name, detail = '') => results.push({ level: 'FAIL', name, detail })

const read = (rel) => {
  const p = path.join(ROOT, rel)
  return fs.existsSync(p) ? fs.readFileSync(p, 'utf8') : null
}
const exists = (rel) => fs.existsSync(path.join(ROOT, rel))

/* ------------------------------------------------------- 1) mod 版本一致 --- */

function checkModVersion() {
  const cfg = read('mc-mod/src/com/dshmc/bridge/Config.java')
  const toml = read('mc-mod/META-INF/neoforge.mods.toml')
  if (!cfg || !toml) return warn('mod 版本一致', '文件缺失，跳过')
  const v1 = /VERSION\s*=\s*"([^"]+)"/.exec(cfg)?.[1]
  const v2 = /\[\[mods\]\][\s\S]*?^version\s*=\s*"([^"]+)"/m.exec(toml)?.[1]
  if (!v1 || !v2) return fail('mod 版本一致', `解析失败 Config=${v1} toml=${v2}`)
  if (v1 !== v2) return fail('mod 版本一致', `Config.java=${v1} ≠ mods.toml=${v2}`)
  pass('mod 版本一致', v1)
}

/* ---------------------------------------------------- 2) 插件配置键一致 --- */

function checkCfgKeys() {
  // 配置默认值已经抽到 mc-player/config.mjs（index.js 从 2282 行往下拆的第一批）
  const js = read('mc-player/config.mjs') || read('mc-player/index.js')
  const yml = read('mc-player/cordis.patch.yml')
  if (!js || !yml) return warn('插件配置键一致', '文件缺失，跳过')

  // config.mjs 里 `export const DEFAULT_CFG = { ... }` 块中 2 空格缩进的键
  const block =
    /export const DEFAULT_CFG = \{([\s\S]*?)\n\}/.exec(js)?.[1] ||
    /const cfg = \{([\s\S]*?)\n {2}\}/.exec(js)?.[1]
  if (!block) return fail('插件配置键一致', '找不到 DEFAULT_CFG / const cfg = { ... }')
  const jsKeys = new Set([...block.matchAll(/^ {2}(\w+):/gm)].map((m) => m[1]))

  // yml 中 config: 下 8 空格缩进的键
  const ymlKeys = new Set([...yml.matchAll(/^ {8}(\w+):/gm)].map((m) => m[1]))

  const onlyJs = [...jsKeys].filter((k) => !ymlKeys.has(k))
  const onlyYml = [...ymlKeys].filter((k) => !jsKeys.has(k))
  if (onlyJs.length || onlyYml.length) {
    return fail(
      '插件配置键一致',
      `仅 JS 默认: [${onlyJs.join(',')}]  仅 yml: [${onlyYml.join(',')}]`,
    )
  }
  pass('插件配置键一致', `${jsKeys.size} 个键`)
}

/* --------------------------------------------------- 3) 词汇表单一来源 --- */

function checkVocabSingleSource() {
  const defs = { KEY_ITEMS: [], TOOL_TIERS: [], HOSTILE: [] }
  const files = walk('.').filter((f) => f.endsWith('.mjs') && !f.includes('node_modules') && !f.includes('.data'))
  for (const rel of files) {
    const text = read(rel)
    if (!text) continue
    if (/^\s*export const KEY_ITEMS\s*=/m.test(text)) defs.KEY_ITEMS.push(rel)
    if (/^\s*export const TOOL_TIERS\s*=/m.test(text)) defs.TOOL_TIERS.push(rel)
    if (/^\s*(export )?const HOSTILE\s*=\s*new Set/m.test(text)) defs.HOSTILE.push(rel)
  }
  const bad = Object.entries(defs).filter(([, v]) => v.length > 1)
  if (bad.length) {
    return fail(
      '词汇表单一定义',
      bad.map(([k, v]) => `${k} 被定义 ${v.length} 次: ${v.join(', ')}`).join('；'),
    )
  }
  pass('词汇表单一定义', Object.entries(defs).map(([k, v]) => `${k}@${v[0] || '未定义'}`).join(' '))
}

/* ------------------------------------------------ 4) mod ↔ 插件动作契约 --- */

function checkActionContract() {
  const java = read('mc-mod/src/com/dshmc/bridge/CommandExecutor.java')
  const js = read('mc-player/index.js')
  if (!java || !js) return warn('动作契约', '文件缺失，跳过')

  // Java 侧支持的动作
  // 支持 `case "a" ->` 和 `case "a", "b" ->` 两种写法，
  // 否则把合并标签的行漏掉会把正常的动作误报成"mod 不支持"。
  const javaActions = new Set()
  for (const m of java.matchAll(/case\s+((?:"[^"]+"\s*,\s*)*"[^"]+")\s*->/g)) {
    for (const q of m[1].matchAll(/"([^"]+)"/g)) javaActions.add(q[1])
  }

  // 插件侧会下发的动作：executeClientAction 里的 br.call('xxx'
  const jsActions = new Set([...js.matchAll(/br\.call\(\s*'([^']+)'/g)].map((m) => m[1]))

  const missing = [...jsActions].filter((a) => !javaActions.has(a))
  if (missing.length) {
    return fail('动作契约', `插件会下发但 mod 不支持: [${missing.join(',')}]（mod 侧已实现: ${[...javaActions].join(',')}）`)
  }
  // 反过来：mod 实现了但插件没用 → 只是提示
  const unused = [...javaActions].filter((a) => !jsActions.has(a))
  const detail = `${jsActions.size} 个动作对齐` + (unused.length ? `；mod 多余未用: [${unused.join(',')}]` : '')
  if (unused.length) return warn('动作契约', detail)
  pass('动作契约', detail)
}

/* ------------------------------------------------- 5) 上行字段契约 --- */

function checkStateFields() {
  const java = read('mc-mod/src/com/dshmc/bridge/StateProvider.java')
  const enc = read('brain2/state-encoder.mjs')
  if (!java || !enc) return warn('上行字段契约', '文件缺失，跳过')

  // mod 输出的顶层字段
  const outFields = new Set(
    [...java.matchAll(/out\.add(?:Property)?\("(\w+)"/g)].map((m) => m[1]),
  )
  // 关键必填字段
  const required = ['inWorld', 'player', 'dayTime', 'inventory', 'blocks', 'entities']
  const miss = required.filter((f) => !outFields.has(f))
  if (miss.length) return fail('上行字段契约', `mod 缺关键字段: [${miss.join(',')}]`)

  // 编码器读了 blocks.near，但 mod 还没输出 → 预期中的"先行依赖"，报 WARN 不报 FAIL
  const encReadsNear = /blocks\s*&&\s*blocks\.near|blocks\.near/.test(enc)
  const modHasNear = /"near"/.test(java)
  if (encReadsNear && !modHasNear) {
    return warn('上行字段契约', '编码器读 blocks.near，mod 尚未输出（P1 计划内）→ 当前恒为 -1')
  }
  if (encReadsNear && modHasNear) return pass('上行字段契约', `mod 已输出 near；共 ${outFields.size} 个字段`)
  pass('上行字段契约', `${outFields.size} 个字段`)
}

/* ------------------------------------------------------ 6) import 无环 --- */

function checkImportCycles() {
  const files = walk('.').filter(
    (f) => (f.endsWith('.mjs') || f.endsWith('.js')) && !f.includes('node_modules') && !f.includes('.data') && !f.includes('/tools/'),
  )
  const graph = new Map()
  for (const rel of files) {
    const text = read(rel)
    if (!text) continue
    const deps = []
    for (const m of text.matchAll(/from\s+'(\.[^']+)'/g)) {
      const resolved = path.posix.normalize(path.posix.join(path.posix.dirname(rel.split(path.sep).join('/')), m[1]))
      deps.push(resolved)
    }
    graph.set(rel.split(path.sep).join('/'), deps)
  }
  const WHITE = 0
  const GRAY = 1
  const BLACK = 2
  const color = new Map()
  const cycle = []
  const dfs = (n, stack) => {
    color.set(n, GRAY)
    for (const d of graph.get(n) || []) {
      if (!graph.has(d)) continue
      if (color.get(d) === GRAY) {
        cycle.push([...stack, n, d].join(' → '))
      } else if ((color.get(d) || WHITE) === WHITE) {
        dfs(d, [...stack, n])
      }
    }
    color.set(n, BLACK)
  }
  for (const n of graph.keys()) if ((color.get(n) || WHITE) === WHITE) dfs(n, [])
  if (cycle.length) return fail('import 无环', cycle[0])
  pass('import 无环', `${graph.size} 个模块`)
}

/* ------------------------------------------- 7) SELFTEST marker 契约 --- */

function checkSelftestContract() {
  const st = read('mc-mod/src/com/dshmc/server/SelfTest.java')
  const e2e = read('tools/e2e.mjs')
  const testing = read('docs/TESTING.md')
  if (!st || !e2e) return warn('SELFTEST 契约', '文件缺失，跳过')
  const modDone = /\[SELFTEST\] DONE pass=/.test(st)
  const e2eDone = e2e.includes('[SELFTEST] DONE')
  if (!modDone || !e2eDone) return fail('SELFTEST 契约', `mod 产出=${modDone} e2e 解析=${e2eDone}`)
  const names = [...new Set([...st.matchAll(/case "([a-z-]+)" ->/g)].map((m) => m[1]))].filter((n) =>
    ['pickup', 'walk', 'astar-budget', 'nofreeze', 'craft-chain', 'flee', 'respawn', 'explore', 'motives', 'trace', 'smelt', 'chest', 'place', 'store', 'memory', 'lowhp-eat', 'bridge', 'run', 'freelook', 'use', 'sleep', 'door-walk', 'companion', 'together', 'house', 'farm', 'talk', 'pit-escape', 'farm-loop', 'mine', 'ride', 'talk-reply', 'shelter', 'wall-probe', 'fall-guard', 'daily-plan', 'bridge-ahead', 'stair-mine', 'explore-unknown', 'mine-down', 'tidy', 'talk-memory', 'talk-persist', 'motive-24h', 'yard', 'drown-escape', 'home-stock', 'policy-hybrid', 'home-anchor', 'ride-boat', 'home-light', 'torch-around', 'combat-pacing', 'combat-kite', 'armor-equip', 'bed-craft', 'sleep-night', 'base-camp', 'cook-meat', 'camp-repair', 'torch-player', 'follow-assist', 'mood-state', 'creeper-fuse', 'craft-sword', 'stats', 'respawn-safe', 'respawn-safe-loop', 'wander-unstick', 'wander-no-target', 'respawn-safe-loop', 'night-shelter', 'phantom-guard', 'death-recover', ].includes(n),
  )
  if (!names.length) return fail('SELFTEST 契约', 'SelfTest 里一个已知场景都没解析到')
  if (testing) {
    const missing = names.filter((n) => !testing.includes('`' + n + '`'))
    if (missing.length) return fail('SELFTEST 契约', `docs/TESTING.md 没写场景：${missing.join(',')}`)
  }
  pass('SELFTEST 契约', names.join(','))
}

/* ------------------------------------------- 8) 测试服端口一致 --- */

function checkTestServerPorts() {
  const setup = read('tools/setup-testserver.mjs')
  const srv = read('tools/testserver.mjs')
  if (!setup || !srv) return warn('测试服端口一致', '文件缺失，跳过')
  const pick = (t, name) => Number(new RegExp(name + '\\s*=\\s*(\\d+)').exec(t)?.[1] || 0)
  for (const k of ['SERVER_PORT', 'RCON_PORT']) {
    const a = pick(setup, k)
    const b = pick(srv, k)
    if (!a || !b) return fail('测试服端口一致', `${k} 解析失败 setup=${a} testserver=${b}`)
    if (a !== b) return fail('测试服端口一致', `${k} setup=${a} ≠ testserver=${b}`)
  }
  pass('测试服端口一致', `game=${pick(setup, 'SERVER_PORT')} rcon=${pick(setup, 'RCON_PORT')}`)
}

/* ------------------------------------------------- 工具函数 --- */

function walk(dir, acc = []) {
  const full = path.join(ROOT, dir)
  if (!fs.existsSync(full)) return acc
  for (const e of fs.readdirSync(full, { withFileTypes: true })) {
    if (e.name === 'node_modules' || e.name === '.data' || e.name === '.git') continue
    const rel = path.join(dir, e.name)
    if (e.isDirectory()) walk(rel, acc)
    else acc.push(rel)
  }
  return acc
}

/* ------------------------------------------------------------ 主流程 --- */

checkModVersion()
checkCfgKeys()
checkVocabSingleSource()
checkActionContract()
checkStateFields()
checkImportCycles()
checkSelftestContract()
checkTestServerPorts()

const icon = { PASS: '✅', WARN: '⚠️ ', FAIL: '❌' }
if (!QUIET) {
  console.log('联动性自检')
  console.log('─'.repeat(74))
}
for (const r of results) {
  if (QUIET && r.level === 'PASS') continue
  console.log(`${icon[r.level]} ${r.name.padEnd(18)} ${r.detail}`)
}
const nFail = results.filter((r) => r.level === 'FAIL').length
const nWarn = results.filter((r) => r.level === 'WARN').length
if (!QUIET) {
  console.log('─'.repeat(74))
  console.log(`${results.length - nFail - nWarn} 通过 / ${nWarn} 警告 / ${nFail} 失败`)
}
process.exitCode = nFail ? 1 : 0
