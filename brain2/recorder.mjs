/**
 * recorder.mjs — C7 数据记录
 *
 * 为什么单独做：行为克隆、世界模型校准、失败分析全靠这份数据。
 * 没有它，跑再久也只是"重复劳动"，不会变聪明。
 *
 * 每条样本 = (抽象状态, 技能, 参数, 结果, 耗时)。
 * 用**追加写 + 按小时分片**，进程被中断也不会丢已写的部分。
 */

import fs from 'node:fs'
import path from 'node:path'

export class Recorder {
  /**
   * @param {object} o
   * @param {string} o.dir       落盘目录
   * @param {number} o.flushMs   自动刷盘间隔（默认 2s）
   * @param {Function} o.emit    日志
   */
  constructor({ dir, flushMs = 2000, emit = () => {} } = {}) {
    this.dir = dir
    this.flushMs = flushMs
    this.emit = emit
    this.buffer = []
    this.stream = null
    this.shard = null
    this.timer = null
    this.stats = { samples: 0, errors: 0, bytes: 0 }
    try {
      fs.mkdirSync(dir, { recursive: true })
    } catch (e) {
      emit('warn', `记录目录创建失败：${(e && e.message) || e}`)
    }
  }

  start() {
    if (this.timer) return
    this.timer = setInterval(() => this.flush(), this.flushMs)
    this.timer.unref?.()
  }

  stop() {
    if (this.timer) clearInterval(this.timer)
    this.timer = null
    this.flush()
  }

  /**
   * 记一条样本。
   * @param {object} o
   * @param {object} o.encoded  encodeAbstractState() 的返回
   * @param {string} o.skill    技能名（如 'gather_log'）
   * @param {object} o.params   技能参数
   * @param {'done'|'fail'|'timeout'} o.outcome
   * @param {number} o.tookMs
   * @param {object} o.extra    额外信息（错误原因、坐标等）
   */
  sample({ encoded, skill, params = {}, outcome = 'done', tookMs = 0, extra = {} }) {
    if (!encoded || !encoded.vec) return
    const rec = {
      t: Date.now(),
      v: 2, // schema 版本，字段变了要升
      h: encoded.hash,
      d: encoded.dim,
      // 向量压到两位小数，体积约 400 B/条
      x: Array.from(encoded.vec, (n) => Math.round(n * 100) / 100),
      stack: skill,
      params,
      outcome,
      tookMs,
      ...extra,
    }
    this.buffer.push(rec)
    this.stats.samples += 1
    if (this.buffer.length >= 200) this.flush()
  }

  flush() {
    if (!this.buffer.length) return
    const now = Date.now()
    const d = new Date(now)
    const shard = `${d.getFullYear()}${String(d.getMonth() + 1).padStart(2, '0')}${String(d.getDate()).padStart(2, '0')}-${String(d.getHours()).padStart(2, '0')}`
    const file = path.join(this.dir, `samples-${shard}.jsonl`)
    if (shard !== this.shard) {
      this.shard = shard
      this.emit('info', `样本落盘：${file}`)
    }
    const lines = []
    for (const r of this.buffer.splice(0)) {
      try {
        lines.push(JSON.stringify(r))
      } catch {
        this.stats.errors += 1
      }
    }
    if (!lines.length) return
    const payload = lines.join('\n') + '\n'
    // 🔴 用同步追加：每 2 秒最多 200 行，开销可忽略；
    //    换成 createWriteStream 的话写盘是异步的，stop() 之后立刻读会读不到。
    try {
      fs.appendFileSync(file, payload, 'utf8')
      this.stats.bytes += Buffer.byteLength(payload)
    } catch (e) {
      this.stats.errors += 1
      this.emit('warn', `样本写入失败：${(e && e.message) || e}`)
    }
  }
}

/**
 * 读回样本（训练/分析用）。
 * 按行流式解析，跳过坏行，不整文件 JSON.parse。
 */
export async function* readSamples(dir, filter = null) {
  const files = (await fs.promises.readdir(dir)).filter((f) => f.endsWith('.jsonl')).sort()
  for (const f of files) {
    const full = path.join(dir, f)
    const text = await fs.promises.readFile(full, 'utf8')
    for (const line of text.split('\n')) {
      if (!line.trim()) continue
      let rec
      try {
        rec = JSON.parse(line)
      } catch {
        continue
      }
      if (rec.v !== 2) continue
      if (filter && !filter(rec)) continue
      yield rec
    }
  }
}

/** 统计样本分布（看数据是否偏科） */
export async function sampleStats(dir) {
  const bySkill = {}
  const byOutcome = {}
  let n = 0
  for await (const r of readSamples(dir)) {
    n += 1
    bySkill[r.stack] = (bySkill[r.stack] || 0) + 1
    byOutcome[r.outcome] = (byOutcome[r.outcome] || 0) + 1
  }
  return { total: n, bySkill, byOutcome }
}
