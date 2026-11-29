#!/usr/bin/env node
/**
 * MCP 冒烟测试：直连 mod 的 `POST /mcp`（JSON-RPC 2.0），走一遍
 * initialize → tools/list → tools/call(status) → tools/call(say)。
 *
 * 用法：node tools/test-mcp.mjs [--url http://127.0.0.1:18766/mcp]
 * 前提：MCS（或测试服）开着，且部署了带 /mcp 的 mod。
 */

const arg = (name, def) => {
  const i = process.argv.indexOf(`--${name}`)
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : def
}
const URL = arg('url', 'http://127.0.0.1:18766/mcp')

let id = 0
async function rpc(method, params, expectOk = true) {
  id++
  const res = await fetch(URL, {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ jsonrpc: '2.0', id, method, params }),
  })
  if (!res.ok) throw new Error(`${method}: HTTP ${res.status}`)
  const json = await res.json()
  if (expectOk) {
    if (json.error) throw new Error(`${method}: ${JSON.stringify(json.error)}`)
    if (json.id !== id) throw new Error(`${method}: id mismatch ${json.id} != ${id}`)
  }
  return json
}

const ok = (name) => console.log(`  PASS  ${name}`)

const init = await rpc('initialize', {
  protocolVersion: '2024-11-05',
  capabilities: {},
  clientInfo: { name: 'mc-dshmc-test', version: '0.1' },
})
if (!init.result?.serverInfo?.name) throw new Error('initialize 缺少 serverInfo')
ok(`initialize: ${init.result.serverInfo.name} ${init.result.protocolVersion}`)

const list = await rpc('tools/list', {})
const names = (list.result?.tools || []).map((t) => t.name)
if (names.length < 5) throw new Error(`tools/list 太少: ${names.join(',')}`)
ok(`tools/list: ${names.join(',')}`)

const status = await rpc('tools/call', { name: 'status', arguments: {} })
const statusText = status.result?.content?.[0]?.text || ''
if (!statusText.includes('Sakura')) throw new Error(`status 返回不像状态: ${statusText.slice(0, 120)}`)
ok(`tools/call status: ${statusText.slice(0, 60)}…`)

const say = await rpc('tools/call', { name: 'say', arguments: { text: 'MCP 冒烟测试' } })
const sayText = say.result?.content?.[0]?.text || ''
if (!sayText.includes('MCP')) throw new Error(`say 返回不对: ${sayText}`)
ok(`tools/call say: ${sayText}`)

const bad = await rpc('tools/call', { name: 'nope', arguments: {} }, false)
if (bad.result?.isError !== true) throw new Error('未知工具没有返回 isError=true')
ok('未知工具 -> isError=true')

console.log('\n✅ MCP 冒烟测试通过')
