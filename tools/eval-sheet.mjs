#!/usr/bin/env node
/**
 * eval-sheet —— M5 真人盲评的工作表/打分器。
 *
 * 两个用途：
 *   1) 生成盲评工作表（Markdown）：把 docs/eval/mc-hle-v*.jsonl 的题面汇总成"只给题、不给版本"
 *      的表格，并把 AI 草稿档位留空，方便人盲评；
 *   2) 统计人工档位：读 {id, verdict} 的 JSONL（0/1/2），输出像人率/可行率/0 档数，
 *      与现有 AI 草稿（draft_verdict）对比。
 *
 * 用法：
 *   node tools/eval-sheet.mjs [--dir docs/eval] [--out <md>] [--limit 31]
 *   node tools/eval-sheet.mjs --score <verdicts.jsonl> [--dir docs/eval] [--json]
 *
 * 档位口径与 docs/EVAL.md §4 一致：2=像人、1=可行但机械、0=明显不对。
 */
import fs from 'node:fs'
import path from 'node:path'

function arg(name, def = null) {
  const i = process.argv.indexOf(`--${name}`)
  if (i < 0) return def
  const v = process.argv[i + 1]
  return v && !v.startsWith('--') ? v : true
}

const dir = String(arg('dir', 'docs/eval'))
const asJson = process.argv.includes('--json')
const scoreFile = arg('score', null)
const outFile = arg('out', null)
const limit = Math.max(1, Number(arg('limit', 31)))

function loadItems() {
  if (!fs.existsSync(dir)) throw new Error(`目录不存在：${dir}`)
  const files = fs.readdirSync(dir)
    .filter((f) => /^mc-hle-v\d+\.jsonl$/.test(f))
    .sort((a, b) => {
      const na = Number(a.match(/v(\d+)/)[1])
      const nb = Number(b.match(/v(\d+)/)[1])
      return na - nb
    })
  if (!files.length) throw new Error(`${dir} 下没有 mc-hle-v*.jsonl`)
  const items = []
  for (const f of files) {
    const lines = fs.readFileSync(path.join(dir, f), 'utf8').split(/\r?\n/)
    let ln = 0
    for (const line of lines) {
      if (!line.trim()) continue
      ln++
      let o
      try {
        o = JSON.parse(line)
      } catch (e) {
        throw new Error(`${f}:${ln} JSON 解析失败：${e.message}`)
      }
      if (!o.id) throw new Error(`${f}:${ln} 缺 id`)
      items.push({ file: f, id: o.id, situation: o.situation || '',
        questions: Array.isArray(o.questions) ? o.questions : [],
        aiVerdict: o.draft_verdict && o.draft_verdict.current_behavior })
    }
  }
  return items
}

function tierOf(v) {
  const n = Number(v)
  return n === 0 || n === 1 || n === 2 ? n : null
}

function rate(tiers) {
  const n = tiers.length
  const t2 = tiers.filter((x) => x === 2).length
  const t1 = tiers.filter((x) => x === 1).length
  const t0 = tiers.filter((x) => x === 0).length
  return {
    total: n, tier2: t2, tier1: t1, tier0: t0,
    likeHumanRate: n ? +(t2 / n * 100).toFixed(1) : null,
    feasibleRate: n ? +(((t2 + t1) / n) * 100).toFixed(1) : null,
  }
}

function scoreMode(file) {
  if (!fs.existsSync(file)) throw new Error(`打分文件不存在：${file}`)
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/)
  const items = loadItems()
  const byId = new Map()
  for (const x of items) byId.set(x.id, byId.has(x.id) ? null : x) // 重复 id 置 null，避免错配
  const tiers = []
  let bad = 0
  for (let i = 0; i < lines.length; i++) {
    if (!lines[i].trim()) continue
    let o
    try {
      o = JSON.parse(lines[i])
    } catch {
      bad++
      continue
    }
    // 优先 row（1-based，工作表 # 列）；旧文件仍支持唯一 id
    let item = null
    if (Number.isInteger(o.row) && o.row >= 1 && o.row <= items.length) {
      item = items[o.row - 1]
    } else if (o.id && byId.get(o.id)) {
      item = byId.get(o.id)
    }
    if (!item) { bad++; continue }
    const v = tierOf(o.verdict)
    if (v === null) { bad++; continue }
    tiers.push(v)
  }
  const human = rate(tiers)
  const aiTiers = items.map((x) => tierOf(x.aiVerdict)).filter((x) => x !== null)
  const ai = rate(aiTiers)
  const data = { scoreFile, badRows: bad, human, aiDraft: ai,
    itemCount: items.length, scoredCount: tiers.length }
  if (asJson) return data
  return [
    `📂 打分文件 ${scoreFile}`,
    `   题 ${items.length} · 已评 ${tiers.length} · 坏行 ${bad}`,
    `   人工：像人率 ${human.likeHumanRate ?? '-'}% · 可行率 ${human.feasibleRate ?? '-'}% · 0 档 ${human.tier0}`,
    `   AI 草稿：像人率 ${ai.likeHumanRate ?? '-'}% · 可行率 ${ai.feasibleRate ?? '-'}% · 0 档 ${ai.tier0}`,
  ].join('\n')
}

try {
  if (scoreFile) {
    const out = scoreMode(scoreFile)
    console.log(typeof out === 'string' ? out : JSON.stringify(out, null, 2))
    process.exit(0)
  }
  const items = loadItems().slice(0, limit)
  const lines = [
    '# MC-HLE 盲评工作表',
    '',
    '> 只看题面判断"她下一秒会做什么"——**不要看 id 前缀版本，也不要先看 AI 草稿**。',
    '> 档位：2=像人、1=可行但机械、0=明显不对（会死/浪费/打转）。',
    '> 填完把 `|` 最后一列改成 0/1/2，另存 JSONL：`{"row":1,"verdict":2}`（row = 表格 # 列）每行一条。',
    '',
    '| # | id | 局面 | 问题 | 你的档位 | 备注 |',
    '| --- | --- | --- | --- | --- | --- |',
  ]
  items.forEach((it, i) => {
    const qs = it.questions.map((q) => q.q || q.ask || '').filter(Boolean).join(' / ')
    const cell = (s) => String(s).replace(/\|/g, '\\|').replace(/\r?\n/g, ' ').slice(0, 300)
    lines.push(`| ${i + 1} | ${it.id} | ${cell(it.situation)} | ${cell(qs)} | （留空） |  |`)
  })
  const md = lines.join('\n') + '\n'
  if (outFile) {
    fs.mkdirSync(path.dirname(path.resolve(outFile)), { recursive: true })
    fs.writeFileSync(outFile, md, 'utf8')
    console.log(`✅ 工作表已写 ${outFile}（${items.length} 题）`)
  } else {
    process.stdout.write(md)
  }
  process.exit(0)
} catch (e) {
  console.error(`❌ ${e.message}`)
  process.exit(1)
}
