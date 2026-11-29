#!/usr/bin/env node
/**
 * stop-client.mjs — 优雅地关掉 Minecraft 客户端
 *
 * 🔴 为什么需要它：以前我用 `Stop-Process -Force` 直接杀 javaw，
 *    但 Minecraft 的自动存档是**每 5 分钟**一次 —— 位置、背包里的变化
 *    在强杀时全丢了。表现就是「你把它挪回家，重启后又回到原来的位置」。
 *
 * 正确做法：给窗口发 WM_CLOSE（`CloseMainWindow`），Minecraft 会正常保存并退出。
 *
 * 用法：
 *   node tools/stop-client.mjs            # 优雅关闭，最多等 20 秒
 *   node tools/stop-client.mjs --force    # 实在关不掉才强杀（会丢存档）
 *   node tools/stop-client.mjs --pid 1234 # 只关指定进程
 */

import { execFileSync } from 'node:child_process'

const argv = process.argv.slice(2)
const has = (f) => argv.includes('--' + f)
const valOf = (f, d) => {
  const i = argv.indexOf('--' + f)
  return i >= 0 && argv[i + 1] && !argv[i + 1].startsWith('--') ? argv[i + 1] : d
}

const FORCE = has('force')
const ONLY_PID = Number(valOf('pid', 0)) || null
const WAIT_MS = Number(valOf('wait', 20000))

function ps(script) {
  const out = execFileSync(
    'powershell',
    ['-NoProfile', '-NonInteractive', '-Command', script],
    { encoding: 'utf8' },
  )
  return out.trim()
}

// 列出所有 java 进程（javaw 和 java 都要，启动器用的可能是任一）
// 🔴 必须排除**服务端**：Minecraft 服务器也是 java，标题里带 "Minecraft server"。
//    曾经因为没排除，把用户的专用服一起关掉了。
// 🔴 白名单而不是黑名单：**只认标题以 "Minecraft" 开头的进程**。
//    Minecraft 客户端的窗口标题一定是 "Minecraft NeoForge* 1.21.1 - ..." / "Minecraft 1.21.1"，
//    而专用服可能是无标题（标题为 java.exe 路径）。用黑名单试过两次，两次都把服务器关了。
const list = ps(
  "Get-Process | Where-Object { $_.ProcessName -like 'java*' } | " +
    "Where-Object { $_.MainWindowTitle -match '^Minecraft' } | " +
    "Select-Object Id,ProcessName,MainWindowTitle | ConvertTo-Json -Compress",
)
let procs = []
try {
  const parsed = JSON.parse(list || '[]')
  procs = Array.isArray(parsed) ? parsed : [parsed]
} catch {
  procs = []
}

if (ONLY_PID) procs = procs.filter((p) => p.Id === ONLY_PID)
if (!procs.length) {
  console.log('没有找到 java 进程')
  process.exit(0)
}

console.log('准备关闭：')
for (const p of procs) {
  console.log(`  PID ${p.Id}  ${p.ProcessName}  ${p.MainWindowTitle || '(无窗口)'}`)
}

if (FORCE) {
  for (const p of procs) {
    console.log(`  强杀 PID ${p.Id}（会丢未保存的存档）`)
    ps(`Stop-Process -Id ${p.Id} -Force -ErrorAction SilentlyContinue`)
  }
  process.exit(0)
}

// 优雅关闭：CloseMainWindow = 发 WM_CLOSE，Minecraft 会走正常退出流程（存档）
for (const p of procs) {
  if (!p.MainWindowTitle) {
    console.log(`  PID ${p.Id} 没有主窗口，无法优雅关闭（请手动处理，或加 --force）`)
    continue
  }
  ps(
    `$p = Get-Process -Id ${p.Id} -ErrorAction SilentlyContinue; ` +
      `if ($p) { $p.CloseMainWindow() | Out-Null }`,
  )
}

const deadline = Date.now() + WAIT_MS
let alive = procs.map((p) => p.Id)
while (Date.now() < deadline) {
  const still = ps(
    "Get-Process | Where-Object { $_.ProcessName -like 'java*' } | " +
      'Select-Object -ExpandProperty Id',
  )
    .split(/\s+/)
    .filter(Boolean)
    .map(Number)
  alive = alive.filter((id) => still.includes(id))
  if (!alive.length) break
  await new Promise((r) => setTimeout(r, 500))
}

if (alive.length) {
  console.log(`\n⚠️ ${WAIT_MS}ms 内没退出：PID ${alive.join(',')}`)
  console.log('  可能卡在保存中。再等等，或确认后用 --force（会丢存档）')
  process.exit(1)
}
console.log('\n✅ 客户端已正常退出（存档已写入）')
