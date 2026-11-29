/**
 * dsh-plugin-mc-player — 让 DSH 里真的有一个 Minecraft 玩家。
 *
 * 设计要点（借鉴 HiyoriAI 的机制，不是照抄代码）：
 *   1. **语义动作**：工具是「砍 20 个木头」「挖 10 个石头」这种一整件事，
 *      不是「往前走 2 格」这种底层操作。一次调用办完，省 token 也省回合。
 *   2. **感知用文字不用图**：自上而下俯视图 + 目视方块 + 方块清单，
 *      比截图便宜、比截图准（数字是硬数据，图要靠猜）。
 *   3. **停滞检测**：位移在 stagnationMs 内不到 stagnationDistance 就判卡住，
 *      立刻放弃并返回原因，绝不闷头重试。
 *   4. **依赖运行时解析**：本机 npm registry 不通，mineflayer 系列已在
 *      profile 的 vendor/mc-deps 里，用 createRequire 从那里解析。
 *
 * 工程约束：
 *   · 只 import node 内置模块，不在 package.json 里声明运行时依赖
 *   · 一切注册放进 ctx.effect 并交出清理函数
 *
 * @module dsh-plugin-mc-player
 */

import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath, pathToFileURL } from 'node:url'

import { Brain, DecisionLog, encodeFeatures, LOG_RE, STONE_RE, HOSTILE, KEY_ITEMS } from './brain.mjs'
import { encodeClientFeatures } from '../brain2/client-encoder.mjs'
import { DEFAULT_CFG } from './config.mjs'
import { createClientTool } from './tools-client.mjs'
import { ClientBridge } from './client-bridge.mjs'
import { encodeAbstractState } from '../brain2/state-encoder.mjs'
import { Recorder } from '../brain2/recorder.mjs'

export const name = 'mc-player'
export const inject = ['systemPrompt', 'webServer']

const PLUGIN_ID = 'mc-player'
const PLUGIN_DIR = path.dirname(fileURLToPath(import.meta.url))

/* ------------------------------------------------------------------ 依赖 --- */

/**
 * 解析依赖的候选基点。
 *
 * 为什么不能直接 `import('mineflayer')` 或 `import('@deepseek-ai/dsh-tools')`：
 * 裸标识符按**本文件位置**逐级向上找 node_modules。插件常以 link: 装在 profile
 * **之外**（本插件就在工作区里），那条路径上既没有 DSH 的包、也没有 mineflayer，
 * 结果就是 MODULE_NOT_FOUND —— 而且被 catch 吞掉，表现为「工具从来没注册上，还没人知道」。
 *
 * 所以显式枚举：插件自己 + profile 的 vendor（mineflayer 系列在这）
 * + $DSH_HOME/profiles 及其下每个 profile（dsh-tools 靠这条）。
 * 用 createRequire 走 Node 正规算法，能正确处理 exports 映射。
 */
function depBases() {
  const bases = [fileURLToPath(import.meta.url)]

  const addProfilesRoot = (root) => {
    if (!root) return
    bases.push(path.join(root, 'index.js'))
    try {
      for (const entry of fs.readdirSync(root, { withFileTypes: true })) {
        if (!entry.isDirectory() || entry.name === 'node_modules') continue
        const dir = path.join(root, entry.name)
        bases.push(path.join(dir, 'index.js'))
        // 每个 profile 的 vendor/mc-deps 都加进来。
        // 不能只依赖 DSH_PROFILE_DIR —— 重启后它是空的，那样 mineflayer 就找不到。
        bases.push(path.join(dir, 'vendor', 'mc-deps', 'node_modules', '_r.js'))
      }
    } catch {
      /* 这个 root 不存在就跳过 */
    }
  }

  if (process.env.DSH_PROFILE_DIR) {
    bases.push(path.join(process.env.DSH_PROFILE_DIR, 'vendor', 'mc-deps', 'node_modules', '_r.js'))
    bases.push(path.join(process.env.DSH_PROFILE_DIR, 'node_modules', '_r.js'))
  }

  const home = process.env.DSH_HOME || path.join(os.homedir(), '.dsh')
  addProfilesRoot(path.join(home, 'profiles'))
  const homeProfiles = path.join(os.homedir(), '.dsh', 'profiles')
  if (path.resolve(homeProfiles) !== path.resolve(path.join(home, 'profiles'))) {
    addProfilesRoot(homeProfiles)
  }

  bases.push(path.join(PLUGIN_DIR, 'node_modules', '_r.js'))
  return [...new Set(bases)]
}

function resolveDep(id) {
  for (const base of depBases()) {
    try {
      return createRequire(base).resolve(id)
    } catch {
      /* 换下一个基点 */
    }
  }
  return null
}

const depCache = new Map()

async function loadDep(id) {
  if (depCache.has(id)) return depCache.get(id)
  const resolved = resolveDep(id)
  if (!resolved) {
    throw new Error(
      `找不到依赖 ${id}。它应该在 ${process.env.DSH_PROFILE_DIR || '<profile>'}` +
        `/vendor/mc-deps/node_modules 下。`,
    )
  }
  const mod = await import(pathToFileURL(resolved).href)
  const value = mod.default ?? mod
  depCache.set(id, value)
  return value
}

let vec3Ctor = null
async function getVec3() {
  if (!vec3Ctor) {
    const m = await loadDep('vec3')
    vec3Ctor = typeof m === 'function' ? m : m.Vec3
  }
  return vec3Ctor
}

/* ------------------------------------------------------------------ 状态 --- */

const state = {
  bot: null,
  connecting: false,
  lastError: null,
  events: [],
  movements: null,
  goals: null,
}

/** 决策机实例（模块级：disconnect 也要能停它） */
// 「家」：夜里别离家太远。首次看到客户端坐标时记为家，持久化到 .data/home.json
/**
 * 基地（base）—— **由用户显式指定**，不是猜的。
 *
 * 为什么不猜：
 *   · "第一次看到客户端的位置" → 那是它当时所在的坑，重启后会被拽回去
 *   · "世界出生点" → 跟实际据点没关系
 *   · "睡过的床" → 客户端拿不到（服务端数据），而且语义也不等于据点
 * 所以：用户说哪里是基地，就是哪里。没设过 = 没有基地（夜里不会往回跑）。
 */
let base = null

/** 每个目标连续失败了几次（决策层用来退让） */
const goalFailed = {}
function baseFile() {
  return path.join(PLUGIN_DIR, '.data', 'base.json')
}
function loadBase() {
  try {
    const p = baseFile()
    if (fs.existsSync(p)) base = JSON.parse(fs.readFileSync(p, 'utf8'))
  } catch {
    base = null
  }
}
function saveBase(b) {
  base = b
  try {
    fs.mkdirSync(path.join(PLUGIN_DIR, '.data'), { recursive: true })
    fs.writeFileSync(baseFile(), JSON.stringify(b), 'utf8')
  } catch {
    /* 存不下也不影响 */
  }
}
loadBase()

/* --- 工作台位置：记住上次放的那张，下次走过去用，而不是再放一张 --- */
/** 上次放下的工作台坐标 {x,y,z}；null 表示没记过 */
let tablePos = null
function tableFile() {
  return path.join(PLUGIN_DIR, '.data', 'table.json')
}
function loadTablePos() {
  try {
    const p = tableFile()
    if (fs.existsSync(p)) tablePos = JSON.parse(fs.readFileSync(p, 'utf8'))
  } catch {
    tablePos = null
  }
}
function saveTablePos(t) {
  tablePos = t
  try {
    fs.mkdirSync(path.join(PLUGIN_DIR, '.data'), { recursive: true })
    fs.writeFileSync(tableFile(), JSON.stringify(t), 'utf8')
  } catch {
    /* 存不下也不影响 */
  }
}
loadTablePos()

/** 账户库（懒建，第一次访问面板接口时初始化） */
let stateAccounts = null

let brain = null
/** 决策机依赖，由 apply() 填（connect 在模块级，需要从这里拿） */
let brainDeps = null

/** connect 在模块级调用它，所以它必须在模块级而不是 apply() 里 */
/** 动态加载的决策引擎（带版本戳，绕开 ESM 缓存） */
let decideImpl = null
let decideStamp = 0
/** 动态加载的编码器（走 brain2 镜像，绕开 ESM 缓存） */
let encodeImpl = null
/** WANDER 失败后的冷静期（毫秒时间戳） */
const wanderCooldown = new Map()
/** 最后一次干了正事（采集/合成/挖掘）的时间戳；喂给 dig_deeper 的冲动 */
let lastProductiveAt = Date.now()

/**
 * 重新加载 brain2 的决策引擎。
 *
 * 🔴 为什么必须动态 import：插件热重载只重新执行入口模块（index.js），
 *    它静态 import 的 ../brain2/*.mjs 仍然命中 Node 的 ESM 缓存。
 *    结果就是「改了 goals.mjs 却还是跑旧逻辑」，排查起来极难。
 *    加 ?v=<时间戳> 强制换一个模块 URL，就能真正拿到新代码。
 */
async function reloadDecider() {
  const stamp = Date.now()
  try {
    // 🔴 为什么要把整个目录拷到临时目录：
    //    Node 的 ESM 缓存按**解析后的 URL** 记。只给入口加 ?v= 不够 ——
    //    decide.mjs 里的 `import './goals.mjs'` 仍会命中旧缓存，
    //    结果就是「改了 goals.mjs 却还在跑旧逻辑」，而且完全不报错。
    //    整目录换路径 → 每个文件的 URL 都变了 → 相对 import 一起变全新实例。
    const srcDir = path.join(PLUGIN_DIR, '..', 'brain2')
    const dstDir = path.join(os.tmpdir(), `dshmc-brain2-${stamp}`)
    fs.mkdirSync(dstDir, { recursive: true })
    let copied = 0
    for (const f of fs.readdirSync(srcDir)) {
      if (!f.endsWith('.mjs')) continue
      fs.copyFileSync(path.join(srcDir, f), path.join(dstDir, f))
      copied += 1
    }
    const mod = await import(pathToFileURL(path.join(dstDir, 'decide.mjs')).href)
    decideImpl = mod.decideLayered
    // 🔴 client-encoder.mjs 也要走镜像。
    //    它是 index.js 顶部的**静态 import**，插件重载时 ESM 缓存会返回旧模块 ——
    //    表现就是「改了编码器、单测也过了、游戏里 features 里根本没那个字段」。
    //    实测：加了 inv.furnace，决策日志里 features.inv 始终没有 furnace。
    try {
      const encMod = await import(pathToFileURL(path.join(dstDir, 'client-encoder.mjs')).href)
      encodeImpl = encMod.encodeClientFeatures
    } catch { /* 老镜像没有这个文件时，保持静态 import 的版本 */ }
    decideStamp = stamp
    // 🔴 只扔 brain 实例，**不要扔 brainDeps**：
    //    deps.decide 是调用时才读 decideImpl 的，所以 deps 本身可以复用；
    //    而 ensureBrain() 要求 brainDeps 非空才能创建实例 ——
    //    上一版把 brainDeps 也置空，结果 mc_brain on 永远起不来（backend:"none"）。
    brain = null
    return { ok: true, stamp, copied }
  } catch (e) {
    return { ok: false, error: (e && e.message) || String(e) }
  }
}

function ensureBrain() {
  if (!brain && brainDeps) brain = new Brain(brainDeps)
  return brain
}

function logFactory(ctx) {
  const sink = (() => {
    try {
      const raw = ctx.logger
      return typeof raw === 'function' ? raw(PLUGIN_ID) : raw
    } catch {
      return null
    }
  })()
  const emit = (level, msg) => {
    try {
      const fn = sink && (sink[level] || sink.info || sink.log)
      if (typeof fn === 'function') fn.call(sink, `[${PLUGIN_ID}] ${msg}`)
      else if (typeof sink === 'function') sink(`[${PLUGIN_ID}] ${msg}`)
    } catch {
      /* 日志失败不影响主流程 */
    }
  }
  return emit
}

function recordLog(kind, text) {
  state.events.push({ at: Date.now(), kind, text: String(text).slice(0, 300) })
  if (state.events.length > 60) state.events.splice(0, state.events.length - 60)
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

/* ------------------------------------------------------------ 拟人化操作 --- */
/*
 * 为什么需要这一层：bot.dig(block, true) 的第二个参数 forceLook 会**瞬间把视角
 * 硬掰到方块上**再开挖，看起来就是机器人。真人转头是有过程的。
 *
 * 所以：先平滑转头 → 停一下 → 再看准了挖 → 挖完随机歇一下。
 */

const rand = (min, max) => min + Math.random() * (max - min)

/** 把角度差折算到 [-PI, PI]，避免转头时绕远路 */
function shortestAngle(delta) {
  let d = delta
  while (d > Math.PI) d -= Math.PI * 2
  while (d < -Math.PI) d += Math.PI * 2
  return d
}

/**
 * 平滑地把视角转到目标点。
 * @param ms 转头总时长，真人一次转头大概 150~350ms
 */
async function smoothLookAt(bot, target, ms = 220) {
  try {
    if (!bot.entity) return
    const eye = bot.entity.position.offset(0, 1.62, 0)
    const dx = target.x - eye.x
    const dy = target.y - eye.y
    const dz = target.z - eye.z
    const flat = Math.sqrt(dx * dx + dz * dz)
    const targetYaw = Math.atan2(-dx, -dz)
    const targetPitch = Math.atan2(dy, flat)

    const startYaw = bot.entity.yaw
    const startPitch = bot.entity.pitch
    const dYaw = shortestAngle(targetYaw - startYaw)
    const dPitch = targetPitch - startPitch

    const steps = Math.max(3, Math.min(12, Math.round(ms / 35)))
    const stepMs = Math.max(25, ms / steps)
    for (let i = 1; i <= steps; i += 1) {
      const t = i / steps
      // ease-out：真人转头是起步快、最后慢慢停
      const k = 1 - (1 - t) * (1 - t)
      try {
        await bot.look(startYaw + dYaw * k, startPitch + dPitch * k, true)
      } catch {
        /* 转身失败不致命 */
      }
      await sleep(stepMs)
    }
  } catch {
    /* 平滑转头失败就退回直接看 */
    try {
      await bot.lookAt(target, true)
    } catch {
      /* ignore */
    }
  }
}

/** 挖一个方块，但动作像人：转头 → 停顿 → 看准了挖 */
async function digLikeHuman(cfg, bot, block) {
  const wants = cfg.humanize !== false
  if (wants) {
    await smoothLookAt(bot, block.position.offset(0.5, 0.5, 0.5), rand(150, 320))
    // 举起镐/手的反应时间
    await sleep(rand(80, 220))
  }
  // forceLook=false：已经看着了，别再瞬移视角
  await bot.dig(block, !wants)
  if (wants) {
    // 挖完不立刻扑下一块
    await sleep(rand(180, 520))
  }
}

/* -------------------------------------------------------------- HTTP 接口 --- */
/* 面板（client.js）通过同源 /mc/api 读状态、发动作，不需要走模型。 */

const API_BASE = '/mcplayer/api'

/* --------------------------------------------------------------- 唤醒机制 --- */
/*
 * 实时监测在插件里（Node 侧）跑，不烧 token；只在需要时叫醒模型。
 *
 * 叫醒方式（借鉴 dsh-mc-agent 的做法，它踩过坑总结出来的唯一可靠通道）：
 *   agent.steer(插件来源的消息)
 *     · 宿主文档原话：「An idle driver starts a turn; a running driver consumes it
 *       at its next step boundary」→ 空闲起一轮（= 唤醒），运行中下一步插话。
 *     · source.kind 必须是 v4 规范值 `plugin:<包名>`，裸 'plugin' 会被会话格式拒绝。
 *     · form:'notice' 让宿主渲染成折叠的一行摘要，而不是冒充用户发言。
 */

const PLUGIN_SOURCE_KIND = 'plugin:dsh-plugin-mc-player'

let hostCreateUserMessage = null
try {
  const req = createRequire(import.meta.url)
  const mod = req('@deepseek-ai/dsh-llm')
  if (mod && typeof mod.createUserMessage === 'function') hostCreateUserMessage = mod.createUserMessage
} catch {
  /* 拿不到宿主实现就用自己的等价物 */
}

function makeUserMessage(input) {
  if (hostCreateUserMessage) {
    try {
      return hostCreateUserMessage(input)
    } catch {
      /* 落到自带实现 */
    }
  }
  return {
    role: 'user',
    content: Array.isArray(input?.content) ? input.content : [],
    source: input?.source ?? { kind: PLUGIN_SOURCE_KIND },
    id: 'msg-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10),
  }
}

/** 记住见过的 agent（steer 只对同一会话的 agent 有效） */
const knownAgents = new Set()

function rememberAgent(agent) {
  if (agent && typeof agent.steer === 'function') {
    knownAgents.add(agent)
    watch.agent = agent
  }
}

/** 把所有已知 agent 都叫一遍（通常只有一个） */
function steerAgents(text, label) {
  let n = 0
  for (const a of knownAgents) {
    try {
      a.steer(
        makeUserMessage({
          content: [{ type: 'text', text }],
          source: {
            kind: PLUGIN_SOURCE_KIND,
            form: 'notice',
            summary: String(label || 'Minecraft').slice(0, 120),
          },
        }),
      )
      n += 1
    } catch (e) {
      diag('steer 失败: ' + ((e && e.message) || e))
    }
  }
  if (n === 0) diag('steer 没有可用 agent（还没见过任何 agent）')
  return n
}

/**
 * 看门狗：收集事件 → 合并 → 限流 → 叫醒。
 * pending 里攒一小段（observeMs）再一次性叫醒，避免连珠炮一句一醒。
 */
const watch = {
  armed: false,
  agent: null,
  pending: [],
  flushTimer: null,
  lastWakeAt: 0,
  wakeTimes: [],
  heartbeatTimer: null,
  record(text) {
    this.pending.push({ at: Date.now(), text: String(text).slice(0, 200) })
  },
  fire(cfg) {
    if (!this.pending.length) return 0
    const now = Date.now()
    // 限流
    this.wakeTimes = this.wakeTimes.filter((t) => now - t < 60000)
    if (this.wakeTimes.length >= (cfg.maxWakePerMinute || 12)) {
      recordLog('watch', `限流：这一分钟已叫醒 ${this.wakeTimes.length} 次，丢弃 ${this.pending.length} 条`)
      this.pending = []
      return 0
    }
    const items = this.pending.splice(0)
    const body =
      '【Minecraft 实时事件】\n' +
      items.map((i) => `· ${i.text}`).join('\n') +
      '\n（这是插件自动叫醒你；要看完整状态用 mc_status / mc_view）'
    const n = steerAgents(body, '游戏里有动静')
    if (n > 0) {
      this.wakeTimes.push(now)
      this.lastWakeAt = now
    }
    return n
  },
  schedule(cfg) {
    if (this.flushTimer) return
    this.flushTimer = setTimeout(() => {
      this.flushTimer = null
      try {
        this.fire(cfg)
      } catch (e) {
        diag('看门狗 fire 出错: ' + ((e && e.message) || e))
      }
    }, Math.max(300, Number(cfg.observeMs) || 1500))
  },
  start(cfg, emit) {
    this.armed = true
    this.pending = []
    this.wakeTimes = []
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer)
    const sec = Number(cfg.heartbeatSec) || 0
    if (sec > 0) {
      this.heartbeatTimer = setInterval(() => {
        if (!this.armed) return
        diag(`心跳到点（backendReady=${backendReady()}，agent=${knownAgents.size}）`)
        if (!backendReady()) return
        // 心跳：让 AI 自己决定要不要继续做事（只在真的连着时才叫）
        this.record(
          '心跳：没有人在跟你说话，你在自己玩。看一眼现在的情况，想想要做什么；' +
            '已经有一件事在做且值得继续，就继续；做完了或闲下来了，就自己找下一件事。',
        )
        this.schedule(cfg)
      }, sec * 1000)
    }
    emit('info', `看门狗已启动（心跳 ${sec || '关'}s，合并窗口 ${cfg.observeMs || 1500}ms）`)
    diag(`看门狗已启动：心跳=${sec || '关'}s observeMs=${cfg.observeMs}`)
  },
  stop() {
    this.armed = false
    this.pending = []
    if (this.flushTimer) {
      clearTimeout(this.flushTimer)
      this.flushTimer = null
    }
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer)
      this.heartbeatTimer = null
    }
  },
}

/** 读请求体并当 JSON 解析（空体返回 {}，坏 JSON 抛错） */
function readJsonBody(req, limit = 1 << 20) {
  return readBody(req, limit).then((s) => {
    const t = String(s || '').trim()
    if (!t) return {}
    return JSON.parse(t)
  })
}

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj)
  res.statusCode = code
  res.setHeader('Content-Type', 'application/json; charset=utf-8')
  res.setHeader('Cache-Control', 'no-store')
  res.end(body)
}

function readBody(req, limit = 1 << 20) {
  return new Promise((resolve, reject) => {
    let size = 0
    const chunks = []
    req.on('data', (c) => {
      size += c.length
      if (size > limit) {
        reject(new Error('请求体过大'))
        req.destroy()
        return
      }
      chunks.push(c)
    })
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    req.on('error', reject)
  })
}

/**
 * 诊断日志：写到 %TEMP%/mc-player-diag.log。
 * DSH 的 ctx.logger 输出位置不好找，排查工具注册失败时直接落文件最可靠。
 * 正常运行时只写几行，不构成负担。
 */
function diag(msg) {
  try {
    const line = `[${new Date().toISOString()}] ${msg}\r\n`
    fs.appendFileSync(path.join(os.tmpdir(), 'mc-player-diag.log'), line, 'utf8')
  } catch {
    /* 诊断失败绝不能影响主流程 */
  }
}

function alive(bot) {
  return Boolean(bot && bot.entity && bot.username)
}

/**
 * 「有没有一个真在游戏里的后端？」
 *
 * 🔴 以前看门狗只认 `alive(state.bot)` —— 那是 mineflayer 后端。
 *    实际跑的是真实客户端（mod 桥），于是心跳/受伤/死亡三类叫醒**一次都不会触发**，
 *    只剩聊天那一条是自己另接的。表现就是"没人说话她就站着不动"。
 */
let clientBridgeRef = null
function backendReady() {
  if (alive(state.bot)) return true
  try {
    return Boolean(clientBridgeRef && clientBridgeRef.connected)
  } catch {
    return false
  }
}

/* ------------------------------------------------------------------ 连接 --- */

function waitForEvent(bot, event, ms, label) {
  return new Promise((resolve, reject) => {
    let done = false
    const finish = (fn, arg) => {
      if (done) return
      done = true
      clearTimeout(timer)
      bot.removeListener(event, onOk)
      bot.removeListener('error', onErr)
      bot.removeListener('kicked', onKick)
      bot.removeListener('end', onEnd)
      fn(arg)
    }
    const onOk = () => finish(resolve)
    const onErr = (e) => finish(reject, new Error(`${label}失败：${(e && e.message) || e}`))
    const onKick = (r) =>
      finish(reject, new Error(`${label}失败：被服务器踢出（${typeof r === 'string' ? r : JSON.stringify(r)}）`))
    const onEnd = (r) => finish(reject, new Error(`${label}失败：连接关闭（${r || 'no reason'}）`))
    const timer = setTimeout(() => finish(reject, new Error(`${label}超时（${ms}ms）`)), ms)
    bot.once(event, onOk)
    bot.once('error', onErr)
    bot.once('kicked', onKick)
    bot.once('end', onEnd)
  })
}

function bindEvents(bot, emit, cfg) {
  bot.on('spawn', () => recordLog('spawn', '进入世界'))
  bot.on('death', () => {
    recordLog('death', '死亡')
    if (cfg.wakeOnDeath !== false) {
      watch.record('我死了。复活后先 mc_status 看清损失，再决定做什么。')
      watch.schedule(cfg)
    }
  })
  bot.on('health', () => {
    if (bot.health !== undefined && bot.health <= 6) {
      recordLog('health', `血量低：${bot.health}`)
      if (cfg.wakeOnDamage !== false) {
        watch.record(`受伤：血量只剩 ${bot.health}。要么跑开，要么吃东西。`)
        watch.schedule(cfg)
      }
    }
  })
  bot.on('kicked', (r) => recordLog('kicked', typeof r === 'string' ? r : JSON.stringify(r)))
  bot.on('end', (r) => {
    recordLog('end', r || '连接关闭')
    watch.stop()
    if (state.bot === bot) {
      state.bot = null
      state.movements = null
      state.goals = null
    }
  })
  bot.on('error', (e) => {
    recordLog('error', (e && e.message) || e)
    emit('warn', `机器人错误：${(e && e.message) || e}`)
  })
  bot.on('chat', (username, message) => {
    if (username === bot.username) return
    recordLog('chat', `${username}: ${message}`)
    // 有人在游戏里说话 → 叫醒 AI（这是"陪玩"最关键的一条）
    if (cfg.wakeOnChat !== false) {
      watch.record(`${username} 在游戏里说：「${message}」——用 mc_say 回他。`)
      watch.schedule(cfg)
    }
  })
  bot.on('physicsTick', () => {
    if (!bot.entity) return
    if (bot.entity.position.y < -64) recordLog('void', `Y=${bot.entity.position.y.toFixed(1)} 可能掉出世界`)
  })
}

async function loadBotPlugins(bot, emit) {
  try {
    const pf = await loadDep('mineflayer-pathfinder')
    const plugin = pf.pathfinder ?? pf.default?.pathfinder
    if (plugin && !bot.pathfinder) bot.loadPlugin(plugin)
    const Movements = pf.Movements ?? pf.default?.Movements
    const goals = pf.goals ?? pf.default?.goals
    if (bot.pathfinder && Movements) {
      const moves = new Movements(bot)
      moves.canDig = true
      moves.allow1by1towers = true
      // ⚠️ 防坠：允许 parkour 会让它跳过悬崖边，实测这样摔死过一次。
      // maxDropDown 限制单次下落格数，配合 canDig 让它宁可挖台阶也不跳下去。
      moves.allowParkour = false
      moves.maxDropDown = 3
      moves.allowSprinting = true
      moves.scafoldingBlocks = []
      bot.pathfinder.setMovements(moves)
      state.movements = moves
    }
    state.goals = goals
  } catch (e) {
    emit('warn', `pathfinder 未加载：${(e && e.message) || e}`)
  }
  for (const [id, field] of [
    ['mineflayer-collectblock', 'collectBlock'],
    ['mineflayer-tool', 'tool'],
    ['mineflayer-pvp', 'pvp'],
  ]) {
    try {
      const m = await loadDep(id)
      const plugin = m.plugin ?? m.default?.plugin
      if (plugin && !bot[field]) bot.loadPlugin(plugin)
    } catch {
      /* 可选插件，缺了不影响基础能力 */
    }
  }
}

async function connect(cfg, opts) {
  if (alive(state.bot)) {
    return { alreadyConnected: true, username: state.bot.username, version: state.bot.version }
  }
  if (state.connecting) throw new Error('正在连接中，请稍候')

  state.connecting = true
  const host = opts.host || cfg.defaultHost || '127.0.0.1'
  const port = Number(opts.port || cfg.defaultPort || 25565)
  const username = opts.username || cfg.defaultUsername || 'DSHAgent'
  const version = opts.version || cfg.defaultVersion || undefined

  try {
    const mineflayer = await loadDep('mineflayer')
    const createBot = mineflayer.createBot ?? mineflayer.default?.createBot
    if (typeof createBot !== 'function') throw new Error('mineflayer.createBot 不可用')

    const bot = createBot({
      host,
      port,
      username,
      auth: 'offline',
      ...(version ? { version } : {}),
    })
    state.bot = bot
    bindEvents(bot, opts.emit, cfg)

    await waitForEvent(bot, 'spawn', 30000, '进入世界')
    await loadBotPlugins(bot, opts.emit)

    recordLog('connect', `已连接 ${host}:${port} 作为 ${username}`)
    state.lastError = null // 连上了就清掉上次的错，免得 mc_status 一直显示旧报错
    // 进服就开看门狗：从现在起游戏里有人说话/我挨打/心跳到点，都会把 AI 叫醒
    try {
      watch.start(cfg, opts.emit)
    } catch (e) {
      opts.emit('warn', `看门狗启动失败：${(e && e.message) || e}`)
    }
    // 决策机：默认**不启动**，必须由 DSH 显式开启（mc_brain on）。
    // 以前这里无条件 start()，客户端一进游戏就被自己接管键盘走起来。
    maybeStartBrain('connect')
    return {
      connected: true,
      host,
      port,
      username: bot.username,
      version: bot.version,
      position: bot.entity?.position,
      pathfinder: Boolean(bot.pathfinder),
    }
  } catch (err) {
    state.lastError = (err && err.message) || String(err)
    try {
      state.bot?.quit?.()
    } catch {
      /* ignore */
    }
    state.bot = null
    throw err
  } finally {
    state.connecting = false
  }
}

function disconnect() {
  const bot = state.bot
  state.bot = null
  state.movements = null
  state.goals = null
  watch.stop()
  try {
    brain?.stop()
  } catch {
    /* ignore */
  }
  if (!bot) return { disconnected: false, reason: '本来就没连' }
  try {
    bot.quit('plugin disconnect')
  } catch {
    try {
      bot.end?.()
    } catch {
      /* ignore */
    }
  }
  return { disconnected: true }
}

/* ------------------------------------------------------------------ 感知 --- */

const GLYPHS = [
  [/^(water|flowing_water|bubble_column)$/, '~'],
  [/^(lava|flowing_lava)$/, '^'],
  [/^(_?[a-z]+_)?log$|_log$/, 'T'],
  [/^(_?[a-z]+_)?leaves$|_leaves$/, 'L'],
  [/^(grass_block|grass|short_grass|tall_grass|fern)$/, '+'],
  [/^(dirt|coarse_dirt|rooted_dirt|podzol|mycelium|farmland|dirt_path)$/, '_'],
  [/^(sand|gravel|sandstone|red_sand|red_sandstone|clay)$/, ':'],
  [/^(coal_ore|iron_ore|copper_ore|gold_ore|redstone_ore|lapis_ore|diamond_ore|emerald_ore)$/, '*'],
  [/^(deepslate.*ore.*|.*_ore)$/, '*'],
  [/^(air|cave_air|void_air)$/, '.'],
  [/^(stone|andesite|diorite|granite|deepslate|tuff|calcite|basalt)$/, '#'],
  [/^(cobblestone|mossy_cobblestone)$/, '#'],
  [/^(snow|snow_block|powder_snow)$/, 'S'],
  [/^(chest|trapped_chest|barrel|furnace|blast_furnace|smoker|crafting_table)$/, 'C'],
  [/^(torch|lantern|glowstone|sea_lantern|shroomlight)$/, 'i'],
]

function glyph(name) {
  for (const [re, g] of GLYPHS) if (re.test(name)) return g
  return 'o'
}

const GLYPH_LEGEND =
  '@=你  .=空气  +=草  _=土  :=沙/砾  #=石  T=原木  L=树叶  ~=水  ^=熔岩  *=矿石  C=容器/台  i=光源  S=雪  o=其它'

async function surfaceBlockAt(bot, x, z, yStart, span) {
  const Vec3 = await getVec3()
  for (let dy = span; dy >= -span; dy -= 1) {
    const y = Math.floor(yStart) + dy
    let b = null
    try {
      b = bot.blockAt(new Vec3(x, y, z))
    } catch {
      b = null
    }
    if (!b) continue
    if (b.name === 'air' || b.name === 'cave_air' || b.name === 'void_air') continue
    return b
  }
  return null
}

async function renderMap(bot, radius) {
  const p = bot.entity.position
  const cx = Math.floor(p.x)
  const cy = Math.floor(p.y)
  const cz = Math.floor(p.z)
  const rows = []
  // dz 步长 2：终端字符高约为宽的两倍，这样画面不会被拉长
  for (let dz = -radius; dz <= radius; dz += 2) {
    let line = ''
    for (let dx = -radius; dx <= radius; dx += 1) {
      if (dx === 0 && dz === 0) {
        line += '@'
        continue
      }
      const b = await surfaceBlockAt(bot, cx + dx, cz + dz, cy, radius)
      line += glyph(b ? b.name : 'air')
    }
    rows.push(line)
  }
  return rows
}

async function nearbyBlocks(bot, radius, filterRe, limit) {
  // 用 mineflayer 自己的 findBlocks：它在世界索引里找并按距离排序，
  // 比手写三重循环快一个数量级（手写半径 32 要 27 万次查找）。
  const positions = bot.findBlocks({
    matching: (b) => {
      if (!b) return false
      if (b.name === 'air' || b.name === 'cave_air' || b.name === 'void_air') return false
      return filterRe ? filterRe.test(b.name) : true
    },
    maxDistance: radius,
    count: 600,
  })
  const map = new Map()
  const p = bot.entity.position
  for (const v of positions) {
    const b = bot.blockAt(v)
    if (!b) continue
    const d = p.distanceTo(v)
    const cur = map.get(b.name) || { name: b.name, count: 0, nearest: null, nearestDistance: Infinity }
    cur.count += 1
    if (d < cur.nearestDistance) {
      cur.nearestDistance = +d.toFixed(1)
      cur.nearest = { x: v.x, y: v.y, z: v.z }
    }
    map.set(b.name, cur)
  }
  let list = [...map.values()].sort((a, b) => a.nearestDistance - b.nearestDistance)
  if (limit) list = list.slice(0, limit)
  return list
}

function inventorySummary(bot) {
  const items = bot.inventory?.items?.() ?? []
  return items
    .map((it) => ({ name: it.name, count: it.count }))
    .sort((a, b) => b.count - a.count)
}

function statusSnapshot(bot) {
  const p = bot.entity?.position
  return {
    connected: alive(bot),
    username: bot.username,
    version: bot.version,
    position: p ? { x: +p.x.toFixed(2), y: +p.y.toFixed(2), z: +p.z.toFixed(2) } : null,
    health: bot.health,
    food: bot.food,
    timeOfDay: bot.time?.timeOfDay,
    dimension: bot.game?.dimension,
    players: Object.keys(bot.players || {}),
    inventory: inventorySummary(bot),
    pathfinder: Boolean(bot.pathfinder),
    lastError: state.lastError,
    recentEvents: state.events.slice(-8),
  }
}

/* ------------------------------------------------------------------ 移动 --- */

/**
 * 走到目标点，带停滞检测。
 * 停滞 = 在 stagnationMs 内位移不足 stagnationDistance 格。
 */
async function gotoPoint(cfg, bot, x, y, z, timeoutMs) {
  if (!bot.pathfinder || !state.goals?.GoalBlock) {
    throw new Error('寻路不可用（pathfinder 未加载）')
  }
  const Vec3 = await getVec3()
  const target = new Vec3(x, y, z)
  const GoalBlock = state.goals.GoalBlock
  const started = Date.now()
  let lastPos = bot.entity.position.clone()
  let lastMovedAt = Date.now()

  bot.pathfinder.setGoal(new GoalBlock(Math.floor(x), Math.floor(y), Math.floor(z)), true)

  try {
    while (Date.now() - started < timeoutMs) {
      await sleep(250)
      if (!alive(bot)) return { ok: false, reason: 'disconnected' }
      const cur = bot.entity.position
      if (cur.distanceTo(target) <= 1.8) {
        return { ok: true, elapsedMs: Date.now() - started, position: { x: cur.x, y: cur.y, z: cur.z } }
      }
      if (cur.distanceTo(lastPos) > cfg.stagnationDistance) {
        lastPos = cur.clone()
        lastMovedAt = Date.now()
      } else if (Date.now() - lastMovedAt > cfg.stagnationMs) {
        return {
          ok: false,
          reason: 'stagnation',
          message: `卡住了：${cfg.stagnationMs}ms 内位移不足 ${cfg.stagnationDistance} 格`,
          position: { x: cur.x, y: cur.y, z: cur.z },
        }
      }
    }
    return { ok: false, reason: 'timeout', message: `超时（${timeoutMs}ms）` }
  } finally {
    try {
      bot.pathfinder.setGoal(null)
    } catch {
      /* ignore */
    }
  }
}

/* ------------------------------------------------------------- 语义动作 --- */

// LOG_RE / STONE_RE 从 brain.mjs 引入（决策机和语义动作共用同一套定义）

/**
 * 找最近的匹配方块。
 * 用 bot.findBlocks（世界索引 + 按距离排序），不要手写三重循环：
 * 半径 32 的三重循环是 65³ ≈ 27 万次查找，会卡住好几分钟。
 *
 * skip: 已经试过够不到的位置集合，避免在同一个方块上死磕。
 */
function findNearestBlockByRe(bot, re, maxDistance, skip, maxVerticalDelta = 6) {
  const positions = bot.findBlocks({
    matching: (b) => Boolean(b) && re.test(b.name),
    maxDistance,
    count: 40,
  })
  const myY = bot.entity.position.y
  for (const v of positions) {
    if (skip && skip.has(`${v.x},${v.y},${v.z}`)) continue
    // ⚠️ 高度差太大的目标不要：实测目标在 y=51、机器人在 y=69 时，
    // 寻路会为了下去而走下悬崖摔死。宁可不挖，也不摔。
    if (Math.abs(v.y - myY) > maxVerticalDelta) continue
    const block = bot.blockAt(v)
    if (!block) continue
    return { block, distance: bot.entity.position.distanceTo(v) }
  }
  return null
}

/**
 * 捡起附近的掉落物。
 *
 * 为什么必须有这一步：bot.dig() 只负责「把方块打碎」，掉落物留在原地。
 * MC 只在 1 格内自动拾取，所以挖 6 格外的方块时东西全丢在地上 ——
 * 实测 mine 报 mined=2 但背包是空的。挖完必须走过去捡。
 */
async function collectDrops(cfg, bot, origin, radius = 8, timeoutMs = 6000) {
  const deadline = Date.now() + timeoutMs
  let trips = 0
  while (Date.now() < deadline) {
    if (!alive(bot)) break
    const items = Object.values(bot.entities || {}).filter((e) => {
      if (!e || e.name !== 'item' || !e.position) return false
      try {
        return e.position.distanceTo(origin) <= radius
      } catch {
        return false
      }
    })
    if (!items.length) break
    // 先捡最近的
    items.sort((a, b) => a.position.distanceTo(origin) - b.position.distanceTo(origin))
    const t = items[0].position
    const walk = await gotoPoint(cfg, bot, t.x, t.y, t.z, Math.min(2500, Math.max(800, deadline - Date.now())))
    trips += 1
    await sleep(250)
    // 走过去之后物品应该进包了；再找不到就退出
    if (!walk.ok && trips >= 4) break
  }
  return trips
}

async function actionPickup(cfg, bot, opts) {
  const radius = Math.max(2, Math.min(24, Number(opts.radius) || 12))
  const before = inventorySummary(bot).reduce((s, i) => s + i.count, 0)
  const trips = await collectDrops(cfg, bot, bot.entity.position.clone(), radius, Number(opts.timeoutMs) || 8000)
  const after = inventorySummary(bot)
  const afterCount = after.reduce((s, i) => s + i.count, 0)
  return { ok: afterCount > before, trips, gained: afterCount - before, inventory: after }
}

async function actionGatherWood(cfg, bot, opts) {
  const want = Math.max(1, Math.min(256, Number(opts.count) || 8))
  const radius = Math.max(8, Math.min(64, Number(opts.radius) || 32))
  const deadline = Date.now() + (opts.timeoutMs || cfg.actionTimeoutMs)
  let mined = 0
  const failures = []
  const skip = new Set()

  while (mined < want && Date.now() < deadline) {
    if (!alive(bot)) return { ok: false, reason: 'disconnected', mined, failures }
    const hit = findNearestBlockByRe(bot, LOG_RE, radius, skip)
    if (!hit) {
      if (skip.size > 0) failures.push(`剩下的目标都够不到（已跳过 ${skip.size} 个）`)
      else failures.push('附近找不到原木了')
      break
    }
    const b = hit.block
    const pos = { x: b.position.x, y: b.position.y, z: b.position.z }
    const key = `${pos.x},${pos.y},${pos.z}`

    const walk = await gotoPoint(cfg, bot, pos.x, pos.y, pos.z, Math.min(20000, deadline - Date.now()))
    if (!walk.ok) {
      // 够不到就跳过这个方块，换下一个 —— 不能整个动作放弃
      failures.push(`走到 ${key} 失败：${walk.reason}`)
      skip.add(key)
      continue
    }

    try {
      // 必须用 Vec3：传普通对象时 mineflayer 的 dig 会在内部调用 pos.floored() 而崩
      const Vec3 = await getVec3()
      const at = new Vec3(pos.x, pos.y, pos.z)
      await digLikeHuman(cfg, bot, bot.blockAt(at) || b)
      // 挖完立刻捡：不捡的话东西留在地上，mined 计数了但背包是空的
      await collectDrops(cfg, bot, at, 8, 4000)
      mined += 1
      recordLog('dig', `挖掉原木 ${key}`)
    } catch (e) {
      failures.push(`挖 ${key} 失败：${(e && e.message) || e}`)
      skip.add(key)
      await sleep(300)
    }
  }

  return {
    ok: mined > 0,
    mined,
    wanted: want,
    remaining: Math.max(0, want - mined),
    inventory: inventorySummary(bot).filter((i) => LOG_RE.test(i.name)),
    failures: failures.slice(-5),
  }
}

async function actionMine(cfg, bot, opts) {
  const want = Math.max(1, Math.min(512, Number(opts.count) || 8))
  const radius = Math.max(4, Math.min(48, Number(opts.radius) || 16))
  const nameRe = opts.block ? new RegExp(`^${String(opts.block).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`) : STONE_RE
  const avoid = new Set(cfg.avoidBlocks || [])
  const deadline = Date.now() + (opts.timeoutMs || cfg.actionTimeoutMs)
  let mined = 0
  const failures = []
  const skip = new Set()

  while (mined < want && Date.now() < deadline) {
    if (!alive(bot)) return { ok: false, reason: 'disconnected', mined, failures }
    const hit = findNearestBlockByRe(bot, nameRe, radius, skip)
    if (!hit) {
      failures.push(skip.size ? `剩下的目标都够不到（已跳过 ${skip.size} 个）` : '附近找不到目标方块')
      break
    }
    const b = hit.block
    const pos = { x: b.position.x, y: b.position.y, z: b.position.z }
    const key = `${pos.x},${pos.y},${pos.z}`

    if (avoid.has(b.name)) {
      // 危险方块：记下并跳过，不中断整个动作
      failures.push(`跳过危险方块 ${b.name} @ ${key}`)
      skip.add(key)
      continue
    }

    const walk = await gotoPoint(cfg, bot, pos.x, pos.y, pos.z, Math.min(15000, deadline - Date.now()))
    if (!walk.ok) {
      failures.push(`靠近 ${key} 失败：${walk.reason}`)
      skip.add(key)
      continue
    }

    // 挖前看一眼头顶：上方紧邻水/熔岩时不开挖，否则会灌进脚边
    try {
      const Vec3 = await getVec3()
      const above = bot.blockAt(new Vec3(pos.x, pos.y + 1, pos.z))
      if (above && avoid.has(above.name)) {
        failures.push(`头顶是 ${above.name}，不挖 ${key}`)
        skip.add(key)
        continue
      }
    } catch {
      /* 拿不到上方方块就照常挖 */
    }

    try {
      // 同 gather_wood：必须用 Vec3，否则 dig 内部 pos.floored() 会崩
      const Vec3 = await getVec3()
      const at = new Vec3(pos.x, pos.y, pos.z)
      await digLikeHuman(cfg, bot, bot.blockAt(at) || b)
      // 挖完立刻捡，否则掉落物留在地上等于白挖
      await collectDrops(cfg, bot, at, 8, 4000)
      mined += 1
    } catch (e) {
      failures.push(`挖 ${key} 失败：${(e && e.message) || e}`)
      skip.add(key)
      await sleep(300)
    }
  }

  return { ok: mined > 0, mined, wanted: want, remaining: Math.max(0, want - mined), failures: failures.slice(-5) }
}

async function actionAttack(cfg, bot, opts) {
  const want = Math.max(1, Math.min(32, Number(opts.count) || 1))
  const radius = Math.max(4, Math.min(32, Number(opts.radius) || 12))
  if (!bot.pvp) return { ok: false, reason: 'pvp 插件未加载' }
  let killed = 0
  for (let i = 0; i < want; i += 1) {
    const target = bot.nearestEntity((e) => e.type === 'mob' || e.type === 'hostile')
    if (!target) break
    try {
      await bot.pvp.attack(target)
      await sleep(1500)
      killed += 1
    } catch (e) {
      return { ok: killed > 0, killed, error: (e && e.message) || String(e) }
    }
  }
  return { ok: killed > 0, killed }
}

async function actionEat(cfg, bot) {
  const foods = inventorySummary(bot).filter((i) =>
    /(cooked|bread|apple|carrot|potato|beef|porkchop|chicken|mutton|rabbit|fish|cod|salmon)/.test(i.name),
  )
  if (!foods.length) return { ok: false, reason: '背包里没有食物' }
  const item = bot.inventory.items().find((i) => foods.some((f) => f.name === i.name))
  if (!item) return { ok: false, reason: '找不到食物格' }
  try {
    await bot.equip(item, 'hand')
    await bot.consume()
    return { ok: true, ate: item.name, food: bot.food }
  } catch (e) {
    return { ok: false, reason: (e && e.message) || String(e) }
  }
}

/* --------------------------------------------------------------- 工具注册 --- */

async function loadDefineTool(emit) {
  const bases = depBases()
  diag(`loadDefineTool: ${bases.length} 个候选基点`)
  for (const base of bases) diag(`   base: ${base}`)
  for (const base of bases) {
    let resolved = ''
    try {
      resolved = createRequire(base).resolve('@deepseek-ai/dsh-tools')
    } catch (e) {
      diag(`   解析失败 ${base}: ${e.code || e.message}`)
      continue
    }
    diag(`   解析成功 -> ${resolved}`)
    try {
      const mod = await import(pathToFileURL(resolved).href)
      if (typeof mod.defineTool === 'function') {
        diag('   ✅ 拿到 defineTool')
        return mod.defineTool
      }
      diag(`   模块里没有 defineTool，导出键: ${Object.keys(mod).slice(0, 8).join(',')}`)
    } catch (e) {
      diag(`   导入失败 ${resolved}: ${(e && e.message) || e}`)
      emit('warn', `导入 ${resolved} 失败：${(e && e.message) || e}`)
    }
  }
  diag('   ❌ 所有基点都没拿到 defineTool')
  return null
}

function textOut() {
  return { schema: { type: 'string' }, render: (_a, v) => [{ type: 'text', text: v }] }
}

export function apply(ctx, rawConfig) {
  const emit = logFactory(ctx)
  diag('=== apply() 开始 ===')
  diag(`DSH_PROFILE_DIR=${process.env.DSH_PROFILE_DIR || '(未设)'}`)
  diag(`DSH_HOME=${process.env.DSH_HOME || '(未设)'}`)
  diag(`PLUGIN_DIR=${PLUGIN_DIR}`)
  diag(`有 systemPrompt: ${Boolean(ctx.systemPrompt)}`)
  diag(`有 inject: ${typeof ctx.inject}`)
  // 用户配置（cordis.patch.yml）优先，缺的用默认值兜底
  const cfg = { ...DEFAULT_CFG, ...(rawConfig || {}) }

  /* ------------------- 客户端后端：特征编码 + 动作执行（L0 第二后端）--- */
  // 决策机有两套后端：mineflayer（香草服）和真实客户端 mod（modded 环境）。
  // 这里把 mod 上报的状态编码成与 brain.mjs **相同的形状**，决策机本身不用改。


  /** 把决策机的动作翻译成 mod 命令 */
  async function executeClientAction(action, features) {
    const br = clientBridge
    if (!br.connected) return { ok: false, error: '客户端未连接' }
    const cur = br.snapshot().state || {}
    const p = cur.player || {}
    try {
      switch (action.type) {
        case 'SMELT': {
          // 先记下背包基准 —— 结束时用"增量"判断有没有真的产出
          // （只查输出格会误报：实测报失败但背包木炭 2->4）
          try {
            const b0 = {}
            for (const it of cur.inventory || []) {
              const n = String(it.item || '').replace('minecraft:', '')
              b0[n] = (b0[n] || 0) + (it.count || 0)
            }
            action._before = b0
          } catch {
            action._before = {}
          }
          // 🔴 没有燃料但有原木 -> 先做木板当燃料。
          //    这是第一处"技能自己补前置条件"：目标层只说"想烧东西"，
          //    技能层发现没燃料，自己把原木变成木板。
          //    （实测：她原木一堆、燃料为零时，smelt 直接卡住跑不了。）
          try {
            const cnt = { ...(action._before || {}) }
            const anyLog = Object.keys(cnt).find((k) => /_log$/.test(k) && cnt[k] > 0)
            const anyPlanks = Object.keys(cnt).some((k) => /_planks$/.test(k) && cnt[k] > 0)
            // 🔴 判据要跟后面的燃料选择保持一致：烧原木（做木炭）时，
            //    木炭**不能**当燃料 —— 所以"有木炭"不算有燃料。
            //    （这里错过一次：以为有 4 个木炭就够了，结果燃料槽选不出来。）
            const hasFuelNow = anyLog
              ? (cnt.coal || 0) > 0 || anyPlanks
              : (cnt.coal || 0) > 0 || (cnt.charcoal || 0) > 0 || anyPlanks
            if (!hasFuelNow && anyLog) {
              const r = await br
                .call('craft', { item: 'planks', count: 2 }, 8000)
                .catch(() => null)
              if (r && r.ok) await new Promise((res) => setTimeout(res, 500))
            }
          } catch {
            /* 准备燃料失败不影响后面按原流程试一次 */
          }
          // 冶炼是一个**多步骤技能**：放炉 → 打开 → 投料 → 等待 → 取出 → 关闭。
          // 目标层只看到"烧东西"一个动作，步骤细节藏在这里（L3 技能层）。
          // 前提：附近已经有一个放好的熔炉（由 PLACE 动作完成）。
          const near = (cur.blocks && cur.blocks.near) || []
          let furn = near.find((b) => String(b.id).includes('furnace'))
          if (!furn) {
            // 🔴 附近没有熔炉，但背包里有 —— 那就先放一个。
            //    原来只认"附近已有熔炉"，而她自己走远之后就永远烧不了
            //    （实测：SMELT 直接报"附近没有熔炉"，而她背包里 furnace x1）。
            const hasFurnItem = ((cur.inventory) || []).some((it) =>
              String(it.item || '').includes('furnace'),
            )
            if (!hasFurnItem) return { ok: false, did: 'smelt', error: '没有熔炉可用' }
            // 放在脚边：优先东南西北四个方向的空位
            const bx = Math.floor(p.x || 0)
            const by = Math.floor(p.y || 0)
            const bz = Math.floor(p.z || 0)
            const spots = [
              { x: bx + 1, y: by, z: bz },
              { x: bx - 1, y: by, z: bz },
              { x: bx, y: by, z: bz + 1 },
              { x: bx, y: by, z: bz - 1 },
            ]
            let placed = null
            for (const s of spots) {
              const r = await br.call('place', { block: 'furnace', x: s.x, y: s.y, z: s.z }, 6000).catch(() => null)
              if (r && r.ok) {
                placed = s
                break
              }
            }
            if (!placed) return { ok: false, did: 'smelt', error: '熔炉放不下去' }
            furn = placed
            await new Promise((r) => setTimeout(r, 400))
          }
          const open = await br.call('containerOpen', { x: furn.x, y: furn.y, z: furn.z }, 6000)
          if (!open || !open.ok) return { ok: false, did: 'smelt', error: '打不开熔炉' }
          await new Promise((r) => setTimeout(r, 400))
          // 找可烧的东西和燃料
          const list1 = await br.call('containerList', {}, 5000)
          const slots = (list1 && list1.menu && list1.menu.menu && list1.menu.menu.slots) || []
          const smeltable = slots.find((s) =>
            /(_log|raw_|_ore|sand$|cobblestone$|beef$|porkchop$|chicken$)/.test(String(s.item || '')),
          )
          // 🔴 燃料**不能**用 logs —— 原木是可烧物，会被 smeltable 先选中，
          //    两个正则都命中同一格时 fuel.i === smeltable.i 会被跳过，
          //    结果输入有料、燃料没有 → 永远"烧炼没产出"。
          //
          // 🔴 而且**烧木炭时不能用木炭当燃料** —— 那是循环消耗，净亏损。
          //    实测：她拿 4 个木炭当燃料去烧原木，烧完木炭没了、新木炭还没产出。
          //    烧木炭这一趟，燃料只认煤/木板。
          const makingCharcoal = /(_log|_wood)/.test(String((smeltable && smeltable.item) || ''))
          const fuelCandidates = makingCharcoal
            ? [(s) => /(^|:)(coal)$/.test(String(s.item || '')), (s) => /(_planks$)/.test(String(s.item || ''))]
            : [
                (s) => /(^|:)(coal|charcoal)$/.test(String(s.item || '')),
                (s) => /(_planks$)/.test(String(s.item || '')),
              ]
          const fuel = fuelCandidates.reduce((acc, pred) => acc || slots.find(pred), null)
          if (!smeltable) {
            await br.call('containerClose', {}, 3000)
            return { ok: false, did: 'smelt', error: '没有可烧的东西' }
          }
          // shift-click 投料（QUICK_MOVE 会自动分配格子）
          await br.call('containerClick', { slot: smeltable.i, button: 0, mode: 1 }, 5000)
          await new Promise((r) => setTimeout(r, 450))
          // 🔴 投完料**必须重读槽位**再投燃料。
          //    第一次 click 之后物品会换格，fuel.i 是投料前算的索引 ——
          //    拿旧索引去点，点到的是别的东西（实测：燃料格始终是空的，
          //    而手动复现一次就成功）。
          if (fuel) {
            const list2a = await br.call('containerList', {}, 5000)
            const slots2a =
              (list2a && list2a.menu && list2a.menu.menu && list2a.menu.menu.slots) || []
            const fuel2 =
              slots2a.find((s) => /(^|:)(coal|charcoal)$/.test(String(s.item || ''))) ||
              slots2a.find((s) => /(_planks$)/.test(String(s.item || '')))
            if (fuel2) {
              await br.call('containerClick', { slot: fuel2.i, button: 0, mode: 1 }, 5000)
              await new Promise((r) => setTimeout(r, 450))
            }
          }
          // 等烧炼（10 秒足够 1-2 个）
          await new Promise((r) => setTimeout(r, 11000))
          const list2 = await br.call('containerList', {}, 5000)
          const outSlots = (list2 && list2.menu && list2.menu.menu && list2.menu.menu.slots) || []
          const out = outSlots.find((s) => s.i === 2 && s.item)
          let got = null
          if (out) {
            await br.call('containerClick', { slot: 2, button: 0, mode: 1 }, 5000)
            await new Promise((r) => setTimeout(r, 450))
            got = String(out.item).replace('minecraft:', '')
          }
          await br.call('containerClose', {}, 3000)
          // 🔴 收尾：把输入/燃料格里剩下的东西取回背包。
          //    shift-click 是整叠投进去的（比如 7 个原木），等 11 秒只烧掉 2-3 个，
          //    剩下的留在炉子里 —— 她走了就不会再回来，等于凭空少了几块木头。
          //    实测：birch_log 7 -> 0，木炭只多了几个，账对不上。
          //    做法：重新打开容器 -> shift-click 输入格和燃料格 -> 再关。
          try {
            const again = await br
              .call('containerOpen', { x: furn.x, y: furn.y, z: furn.z }, 5000)
              .catch(() => null)
            if (again && again.ok) {
              await new Promise((res) => setTimeout(res, 300))
              for (const slotIdx of [0, 1]) {
                await br.call('containerClick', { slot: slotIdx, button: 0, mode: 1 }, 4000)
                await new Promise((res) => setTimeout(res, 250))
              }
              await br.call('containerClose', {}, 3000)
            }
          } catch {
            /* 回收失败不影响主流程 */
          }
          // 🔴 不能只凭"输出格有没有东西"判断成败。
          //    实测：SMELT 报 got:null / "烧炼没产出"，但背包里木炭从 2 涨到 4 ——
          //    东西其实已经到手了（烧炼在等待期间完成、或产物已进背包）。
          //    现在再查一次背包，用**实际增量**作为成功判据。
          if (!got) {
            try {
              const st2 = clientBridge.snapshot().state || {}
              const cnt = {}
              for (const it of st2.inventory || []) {
                const n = String(it.item || '').replace('minecraft:', '')
                cnt[n] = (cnt[n] || 0) + (it.count || 0)
              }
              const before = (action._before) || {}
              const produced = ['charcoal', 'iron_ingot', 'copper_ingot', 'glass', 'stone']
              for (const n of produced) {
                if ((cnt[n] || 0) > (Number(before[n]) || 0)) {
                  got = n
                  break
                }
              }
            } catch {
              /* ignore */
            }
          }
          return { ok: Boolean(got), did: 'smelt', got, error: got ? undefined : '烧炼没产出' }
        }
        case 'SURFACE': {
          // 🔴 以前只是 jump 一下 —— 在 10 格深的竖井里毫无意义（实测被困 10 分钟）。
          //    现在让 mod 挖台阶往上爬。
          const r = await br.call('surface', {}, 8000).catch(() => null)
          return { ok: Boolean(r && r.ok), did: 'surface' }
        }
        case 'FLEE': {
          const from = action.from || features.hostile || { dx: 0, dz: 1 }
          const len = Math.hypot(from.dx || 0, from.dz || 0) || 1
          const r = await br.call('walk', {
            x: (p.x || 0) - ((from.dx || 0) / len) * 14,
            z: (p.z || 0) - ((from.dz || 0) / len) * 14,
            ms: 6000,
          })
          return { ok: Boolean(r.ok), did: 'flee' }
        }
        case 'MOVE_AWAY': {
          const r = await br.call('walk', { x: (p.x || 0) + 8, z: p.z || 0, ms: 5000 })
          return { ok: Boolean(r.ok), did: 'move_away' }
        }
        case 'WANDER': {
          // 🔴 四处走失败后别立刻再试 —— 实测会 2 次/秒地"idle -> WANDER 失败 -> idle"
          //    打转（354 次 / 2.8 分钟）。真人走不动会先站一会儿，不是每秒撞一次墙。
          {
            const key = 'wander'
            const now = Date.now()
            const last = wanderCooldown.get(key) || 0
            if (now - last < 20000) {
              return { ok: true, did: 'wander_wait', note: '上个方向走不通，先等一会儿' }
            }
            wanderCooldown.set(key, now)
          }
          // 不知道该干嘛 → 四处走走，别站着发呆。
          //
          // 🔴 距离要**由近到远**试。实测（第 83 轮，10 分钟观察）：
          //    她卡在一个奇怪的位置（脚下空气、onGround 却是 true），
          //    位置 10 分钟没变、95% 的决策都是 idle。
          //    手动 goto 到 4 格外的点 → 立刻脱困；
          //    goto 到 54 格外的家 → 连失败 9 次。
          //    结论：卡住时 A* 能规划近路、规划不了远路。
          //    所以 WANDER 先试小的，成功了再慢慢走远。
          for (const d of [5, 10, 18]) {
            const ang = Math.random() * Math.PI * 2
            const nx = (p.x || 0) + Math.cos(ang) * d
            const nz = (p.z || 0) + Math.sin(ang) * d
            const r = await br
              .call('walk', { x: nx, y: p.y, z: nz, ms: 5000 + d * 250 }, 8000)
              .catch(() => null)
            if (r && r.ok) {
              return { ok: true, did: 'wander', dist: d, to: { x: Math.round(nx), z: Math.round(nz) } }
            }
          }
          return { ok: false, did: 'wander', error: '三个距离都走不通' }
        }
        case 'HUNT': {
          // 打最近的动物拿肉（进食链路的第一环）。
          // 用现有原语组合：走近 → 打 → 检查背包有没有肉。
          const isFood = (n) => /(beef|porkchop|chicken|mutton|rabbit|rotten_flesh)/.test(n)
          const countFood = (st) =>
            ((st && st.inventory) || []).reduce(
              (s, it) => s + (isFood(String(it.item || '').replace('minecraft:', '')) ? Number(it.count) || 0 : 0),
              0,
            )
          const before = countFood(cur)
          for (let round = 0; round < 14; round += 1) {
            const st = br.snapshot().state || {}
            const animals = ((st.entities) || [])
              .filter((e) => /cow|pig|sheep|chicken|rabbit/.test(String(e.type || '')))
              .sort((a, b) => a.dist - b.dist)
if (!animals.length) {
              // 附近没动物 → 让 Baritone 往没去过的区块走，再找一轮
              await br.call('task', { kind: 'explore' }, 5000).catch(() => null)
              await sleep(3500)
              const st2 = br.snapshot().state || {}
              const again = ((st2.entities) || []).filter((e) =>
                /cow|pig|sheep|chicken|rabbit/.test(String(e.type || '')),
              )
              if (!again.length) {
                return { ok: false, did: 'hunt', error: '探索一段后仍未找到动物', round }
              }
              continue
            }
            const a = animals[0]
            if (a.dist > 3.5) {
              await br.call('walk', { x: a.x, y: a.y, z: a.z, stopDist: 2 }, 8000)
              await sleep(500)
            } else {
              await br.call('attack', { radius: 4.5 }, 3000)
              await sleep(650)
            }
            const now = countFood(br.snapshot().state)
            if (now > before) return { ok: true, did: 'hunt', gained: now - before }
          }
          return { ok: false, did: 'hunt', error: '打了 14 轮没拿到肉' }
        }
        case 'GOTO': {
          // 回家 / 去指定坐标（夜里离家太远时用）
          const r = await br.call('walk', { x: Number(action.x), z: Number(action.z) }, 8000)
          return { ok: Boolean(r.ok), did: 'goto', target: r.target || null, reason: action.reason || null }
        }
        case 'ATTACK': {
          const r = await br.call('attack', { radius: 6 })
          return { ok: Boolean(r.ok), did: 'attack' }
        }
        case 'CRAFT': {
          // ⚠️ 规划器还没落地，这里用一张小依赖表自动补齐前置材料。
          //    例：木镐需要 3 木板 + 2 木棍；木棍需要 2 木板；木板需要 1 原木。
          //    全部走服务端权威合成（客户端配方书路径实测不生效）。
          // 每个配方"需要多少"是叠加的：木镐要 3 木板 + 2 木棍，
          // 而 2 木棍又要吃掉 2 木板 → 总共需要 5 木板。
          // 所以这里给的是**含中间消耗**的够用量，宁可多做一点。
          const CRAFT_DEPS = {
            crafting_table: { planks: 4 },
            stick: { planks: 2 },
            wooden_pickaxe: { planks: 8, stick: 4 },
            wooden_sword: { planks: 6, stick: 3 },
            wooden_axe: { planks: 8, stick: 4 },
            wooden_shovel: { planks: 4, stick: 2 },
          }
          const snapNow = () => br.snapshot().state || {}
          const names = (st) => ((st && st.inventory) || []).map((i) => String(i.item || '').replace('minecraft:', ''))
          const countOf = (st, test) => {
            const inv = (st && st.inventory) || []
            return inv.reduce((s, it) => {
              const n = String(it.item || '').replace('minecraft:', '')
              return s + (test(n) ? Number(it.count) || 0 : 0)
            }, 0)
          }
          // 身上有哪种原木，就做哪种木板（配方按木头种类区分）
          const plankId = () => {
            const log = names(snapNow()).find((n) => /_log$/.test(n))
            return log ? log.replace(/_log$/, '_planks') : 'oak_planks'
          }
          // 逻辑物品 → 实际物品 id 与匹配器
          const resolve = (id) => {
            if (id === 'planks') return { id: plankId(), test: (n) => n.endsWith('_planks') }
            if (id === 'stick') return { id: 'stick', test: (n) => n === 'stick' }
            return { id, test: (n) => n === id }
          }

          /** 确保身上至少有 n 个 id（递归补前置） */
let craftFailReason = null
          const ensure = async (id, n, depth = 0) => {
            if (depth > 3) return false
            const r = resolve(id)
            // 一次合成可能只产出 4 个，不够就再来一次；最多试 4 轮避免死循环
            for (let attempt = 0; attempt < 4; attempt += 1) {
              if (countOf(snapNow(), r.test) >= n) return true
              // 🔴 不再用写死的 CRAFT_DEPS 猜材料：直接问模组要真实配方。
              //    以前写死 wooden_pickaxe 要 planks:8，她明明有 4 块（够做）
              //    却被判成不够 → 去补木板 → 没原木 → 报"材料不足"。
              const recipe = await br.call('recipe', { item: r.id }, 4000).catch(() => null)
              const ings = (recipe && recipe.ok && recipe.recipe && recipe.recipe.ingredients) || null
              if (ings && ings.length) {
                // 🔴 必须按"每种材料要几个"来补，不能每个格子都当 1 个。
                //    木镐配方 = 3 个木板格 + 2 个木棍格；每格只保证 1 个的话，
                //    最后只有 1 块木板 → 合成静默失败
                //    （实测：craft(wooden_pickaxe) 报成功但背包没有增加）。
                const need = new Map()
                for (const opts of ings) {
                  // 每种材料挑一个"身上已有的"，否则挑第一个候选
                  // 🔴 别选"根本搞不到"的材料（bamboo 版配方排在前面那种）
                  const usable = opts.filter((o) => !/bamboo/.test(o) || countOf(snapNow(), (n) => n === o) > 0)
                  const pool2 = usable.length ? usable : opts
                  const picked = pool2.find((o) => countOf(snapNow(), (n) => n === o) > 0) || pool2[0]
                  need.set(picked, (need.get(picked) || 0) + 1)
                }
                for (const [picked, cnt] of need) {
                  if (!(await ensure(picked, cnt, depth + 1))) {
                    if (!craftFailReason) craftFailReason = `缺材料 ${picked}×${cnt}（做 ${id} 需要）`
                    return false
                  }
                }
              } else {
                const deps = CRAFT_DEPS[id]
                if (deps) {
                  for (const [dep, per] of Object.entries(deps)) {
                    if (!(await ensure(dep, per, depth + 1))) return false
                  }
                }
              }
              const before = countOf(snapNow(), r.test)
              const res = await br.call('craft', { item: r.id, count: 1 }, 9000)
if (!res.ok) {
                craftFailReason = `craft(${r.id}) 返回失败：${res.error || '无原因'}`
                return false
              }
              const t0 = Date.now()
              let gained = false
              while (Date.now() - t0 < 5000) {
                await sleep(250)
                if (countOf(snapNow(), r.test) > before) {
                  gained = true
                  break
                }
              }
if (!gained) {
                craftFailReason = `craft(${r.id}) 报成功但背包没有 ${r.id} 增加`
                return false
              }
            }
            return countOf(snapNow(), r.test) >= n
          }

          // 🔴 3x3 配方必须**先打开工作台**，否则 craft 一律失败。
          //    以前没有这一步：她做出木镐后永远做不出石镐（石镐是 3x3）。
          const preRecipe = await br.call('recipe', { item: String(action.item) }, 4000).catch(() => null)
          if (preRecipe && preRecipe.ok && preRecipe.recipe && preRecipe.recipe.grid === 3) {
            const st0 = snapNow()
            const menuKind = String((st0.menu && st0.menu.kind) || '')
            if (!/Crafting/i.test(menuKind)) {
              let tbl = (((st0.blocks || {}).near) || []).find((b) =>
                String(b.id || '').includes('crafting_table'),
              )
              // 🔴 附近没有，但**上次放的那张还在** → 走过去用它，不要再放一张。
              //    原来只查 blocks.near（扫描半径有限），走开几格就当作"没有"，
              //    于是每合成一次就在地上多放一张工作台 —— 实测地上堆了一大片。
              if (!tbl && tablePos) {
                const pp0 = st0.player || {}
                const dt = Math.hypot((pp0.x || 0) - tablePos.x, (pp0.z || 0) - tablePos.z)
                if (dt > 2 && dt < 48) {
                  const g = await br
                    .call('walk', { x: tablePos.x, y: tablePos.y, z: tablePos.z, ms: 12000 }, 15000)
                    .catch(() => null)
                  if (g && g.ok) {
                    const stG = snapNow()
                    tbl = (((stG.blocks || {}).near) || []).find((b) =>
                      String(b.id || '').includes('crafting_table'),
                    )
                  }
                }
                // 走过去还是没有 → 说明那张已经不在了，作废记录
                if (!tbl) saveTablePos(null)
              }
              if (!tbl) {
                // 身上有工作台就放一个到脚边；没有就**先做一张**。
                const stNow = snapNow()
                let hasTblItem = ((stNow.inventory) || []).some((i) =>
                  String(i.item || '').includes('crafting_table'),
                )
                if (!hasTblItem) {
                  // 做工作台要 4 木板（2x2 配方，背包里就能合）
                  const made = await ensure('crafting_table', 1, 1)
                  hasTblItem = Boolean(made)
                }
                if (hasTblItem) {
                  const pp = stNow.player || {}
                  const bx = Math.floor(pp.x || 0)
                  const by = Math.floor(pp.y || 0)
                  const bz = Math.floor(pp.z || 0)
                  for (const [ox, oz] of [[1, 0], [0, 1], [-1, 0], [0, -1]]) {
                    const r = await br.call('place', { x: bx + ox, y: by, z: bz + oz, block: 'crafting_table' }, 4000).catch(() => null)
                    if (r && r.placed) {
                      // 记住这张的位置，下次走过去用，别再放新的
                      saveTablePos({ x: bx + ox, y: by, z: bz + oz })
                      break
                    }
                  }
                  const st1 = snapNow()
                  tbl = (((st1.blocks || {}).near) || []).find((b) =>
                    String(b.id || '').includes('crafting_table'),
                  )
                } else {
                  // 🔴 说人话：告诉她缺什么，别只报"合成失败"
                  const invNow = (stNow.inventory) || []
                  const planks = invNow
                    .filter((i) => String(i.item || '').includes('_planks'))
                    .reduce((s, i) => s + (Number(i.count) || 0), 0)
                  const logs = invNow
                    .filter((i) => String(i.item || '').endsWith('_log'))
                    .reduce((s, i) => s + (Number(i.count) || 0), 0)
                  return {
                    ok: false,
                    did: 'craft:' + action.item,
                    error:
                      `${action.item} 需要工作台(3x3)，但做工作台要 4 木板；` +
                      `现在只有 木板×${planks}、原木×${logs} —— 先去砍树`,
                  }
                }
              }
              if (tbl && Number.isFinite(tbl.x)) {
                await br.call('containerOpen', { x: tbl.x, y: tbl.y, z: tbl.z }, 4000).catch(() => null)
                await sleep(400)
              }
            }
          }

          const okCraft = await ensure(String(action.item), Number(action.count) || 1)
          if (!okCraft) {
            return {
              ok: false,
              did: 'craft:' + action.item,
              error: craftFailReason || `合成 ${action.item} 失败（未记录原因）`,
            }
          }
          return { ok: true, did: 'craft:' + action.item, gained: 1 }
        }
        case 'SELECT_SLOT': {
          const r = await br.call('selectSlot', { slot: Number(action.slot) || 0 })
          return { ok: Boolean(r.ok), did: 'select_slot', error: r.error || null }
        }
        case 'USE_ITEM': {
          const r = await br.call('useItem', { hand: action.hand || 'main' })
          return { ok: Boolean(r.ok), did: 'use_item' }
        }
        case 'FOLLOW_PLAYER': {
          const other = (cur.players || [])[0] || null
          if (!other) return { ok: false, error: '附近没有别的玩家' }
          const r = await br.call('walk', { x: other.x, z: other.z, ms: 5000, stopDist: 2.5 }, 7000)
          return { ok: Boolean(r.ok), did: 'follow', target: other.name }
        }
        case 'EAT': {
          // 找到快捷栏里的食物（0~8），切过去再右键
          const foods = /(bread|cooked_|apple|carrot|potato|beef|chicken|mutton|porkchop|rotten_flesh|cod|salmon|tropical_fish)/
          const slotItem = (cur.inventory || []).find(
            (it) => Number(it.slot) >= 0 && Number(it.slot) <= 8 && foods.test(String(it.item || '')),
          )
          if (!slotItem) return { ok: false, error: '快捷栏里没有食物' }
          await br.call('selectSlot', { slot: Number(slotItem.slot) })
          await sleep(150)
          const r = await br.call('useItem', { hand: 'main' })
          return { ok: Boolean(r.ok), did: 'eat', item: slotItem.item }
        }
        case 'GATHER': {
          // kind 决定挖什么：log / stone / iron_ore / copper_ore / coal_ore …
          // 🔴 以前只支持 log 和 stone 两种，其他一律当 stone ——
          //    于是"挖铁矿"这个目标根本没法表达（GATHER kind='iron_ore' 会去挖石头）。
          const want = action.kind === 'log' ? 'log' : action.kind === 'stone' ? 'stone' : String(action.kind || 'stone')
          // 🔴 成功判据必须看**背包变化**，不能看 digNearest 的 ok ——
          //    它只代表"设了目标"，目标够不着时也会返回 ok，导致无限重试同一个位置。
          const matcher =
            want === 'log'
              ? /_log$/
              : want === 'stone'
                ? /^(cobblestone|stone|deepslate|andesite|diorite|granite|tuff|calcite)$/
                : new RegExp(`^${String(want).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`)
          const countOf = (st) => {
            const inv = (st && st.inventory) || []
            return inv.reduce((s, it) => {
              const name = String(it.item || '').replace('minecraft:', '')
              return s + (matcher.test(name) ? Number(it.count) || 0 : 0)
            }, 0)
          }

          const before = countOf(cur)
          // 🔴 搜索半径随失败次数扩大：24 → 34 → 40。
          //    以前每次都死磕同样的 24 格，附近树够不着就永远放弃。
          const woodFails = Number(goalFailed.gather_wood || 0)
          const searchRadius = woodFails >= 4 ? 40 : woodFails >= 2 ? 34 : 24
          const r = await br.call('digNearest', { block: want, radius: searchRadius }, 6000)
          if (!r.ok) {
            // 附近没有 → 换个方向走一段再找，别原地死磕
            const ang = Math.random() * Math.PI * 2
            const dist = 18 + Math.random() * 10
            const nx = (p.x || 0) + Math.cos(ang) * dist
            const nz = (p.z || 0) + Math.sin(ang) * dist
            const w = await br.call('walk', { x: nx, z: nz, ms: 8000 }, 9000).catch(() => ({ ok: false }))
            return { ok: false, did: 'gather_' + want, explored: Boolean(w.ok), error: r.error }
          }

          // 🔴 Baritone 的 mine 流程**自己会走过去、挖、捡**，所以不在这里手动 walk/pickup —
          //    发一个 goto/pickup 会把正在进行的 mine 进程打断。
          //    我们只负责：下发任务 → 等背包数字变化。
          let after = before
          const started = Date.now()
          while (Date.now() - started < 60000) {
            await sleep(500)
            const snap = br.snapshot().state || {}
            after = countOf(snap)
            if (after > before) break
            // 🔴 别盲等 60 秒：模组会报「挖掘作业还在跑吗」。
            //    作业结束且背包没涨 = 她够不着/没目标，立刻返回，让决策机换目标。
            //    （实测：她卡在 GATHER 里轮询 60 秒，人看着像"发呆"，其实在空等）
            const job = snap.mineJob
            if (job && !job.active && Date.now() - started > 3000) {
              // 🔴 挖不到不能原地重试：决策机会一直选 gather_wood，
              //    人就杵在那儿不动（实测：20 秒背包不变，位置也不变）。
              //    往随机方向走一段，换个地方再找。
              const ang = Math.random() * Math.PI * 2
              const d2 = 14 + Math.random() * 10
              const nx = (p.x || 0) + Math.cos(ang) * d2
              const nz = (p.z || 0) + Math.sin(ang) * d2
              await br.call('walk', { x: nx, y: p.y, z: nz, ms: 6000 }, 8000).catch(() => null)
              return {
                ok: false,
                did: 'gather_' + want,
                error: '附近没有够得着的目标，已换个地方',
                movedTo: { x: Math.round(nx), z: Math.round(nz) },
              }
            }
          }

          if (after <= before) {
            return {
              ok: false,
              did: 'gather_' + want,
              error: '等了 60 秒背包没增加（Baritone 找不到目标或路径不可达）',
              at: r.sent || null,
            }
          }
          return { ok: true, did: 'gather_' + want, gained: after - before, at: r.sent || null }
        }
        default:
          return { ok: false, error: '客户端后端不支持 ' + action.type }
      }
    } catch (e) {
      return { ok: false, error: (e && e.message) || String(e) }
    }
  }

  /* ------------------------------------------------------- 决策机（L1）--- */

  const DATA_DIR = path.join(PLUGIN_DIR, '.data')
  const brainLog = new DecisionLog(path.join(DATA_DIR, 'decisions'), emit)

  /* ------------------------------------------ 客户端 mod 桥（L0 第二后端）--- */
  // mod 跑在真实 NeoForge 客户端里，主动 POST 状态上来；这里当接收端。
  const clientBridge = new ClientBridge({
    port: Number(cfg.clientBridgePort) || 18765,
    username: String(cfg.clientUsername || 'Sakura'),
    emit,
  })
  // 模块级看门狗要能问到"客户端在不在"（见 backendReady）
  clientBridgeRef = clientBridge
  // 🔴 看门狗在**插件加载时**就开，而不是等 mineflayer connect（真实客户端模式下永远不会调 connect）
  try {
    watch.start(cfg, emit)
  } catch (e) {
    emit('warn', `看门狗启动失败：${(e && e.message) || e}`)
  }

  /* ------------------- P0：样本记录（行为克隆的原料）------------------- */
  // 每次「决策 → 执行 → 结果」都落一条：抽象状态向量 + 技能 + 参数 + 结果 + 耗时。
  // 没有这份数据，跑再久也不会变聪明。
  const recorder = new Recorder({ dir: path.join(DATA_DIR, 'samples'), emit });

  /**
   * 附近找不到资源时，往一个"看起来不是水/岩浆"的方向走一段。
   * 失败要变成有信息量的动作，而不是原地 10Hz 重试。
   */
  async function exploreStep(bot, dist = 26) {
    const p = bot.entity.position
    const Vec3 = await getVec3()
    const dirs = [[1, 0], [-1, 0], [0, 1], [0, -1], [1, 1], [1, -1], [-1, 1], [-1, -1]]
    // 打乱，免得总往同一个方向跑
    for (let i = dirs.length - 1; i > 0; i -= 1) {
      const j = Math.floor(Math.random() * (i + 1))
      const t = dirs[i]
      dirs[i] = dirs[j]
      dirs[j] = t
    }
    for (const [dx, dz] of dirs) {
      const len = Math.hypot(dx, dz) || 1
      const tx = Math.round(p.x + (dx / len) * dist)
      const tz = Math.round(p.z + (dz / len) * dist)
      const ty = Math.round(p.y)
      // 目标点两格高处如果是水/岩浆就跳过这个方向
      const probe = bot.blockAt(new Vec3(tx, ty + 2, tz))
      if (probe && /water|lava/.test(probe.name)) continue
      const r = await gotoPoint(cfg, bot, tx, ty, tz, 15000)
      if (r.ok) return { explored: true, to: { x: tx, y: ty, z: tz } }
    }
    return { explored: false }
  }

  /** 把决策机的动作落成真实操作 */
  async function executeBrainAction(action, features) {
    const bot = state.bot
    if (!alive(bot)) return { skipped: 'not_connected' }
    const p = bot.entity.position

    switch (action.type) {
      case 'SURFACE': {
        // 抬头向上、按住跳跃浮出水面
        await smoothLookAt(bot, p.offset(0, 8, 0), 150)
        bot.setControlState('jump', true)
        await sleep(1200)
        bot.setControlState('jump', false)
        return { ok: true, did: 'surface' }
      }
      case 'FLEE': {
        const from = action.from || features.hostile || { dx: 0, dz: 1 }
        let dx = -(from.dx || 0)
        let dz = -(from.dz || 0)
        const len = Math.hypot(dx, dz) || 1
        const r = await gotoPoint(cfg, bot, p.x + (dx / len) * 14, p.y, p.z + (dz / len) * 14, 8000)
        return { ok: r.ok, did: 'flee', why: r.reason }
      }
      case 'MOVE_AWAY': {
        const r = await gotoPoint(cfg, bot, p.x + 8, p.y, p.z, 6000)
        return { ok: r.ok, did: 'move_away', why: r.reason }
      }
      case 'ATTACK': {
        const r = await actionAttack(cfg, bot, { count: 1, radius: 6 })
        return { ok: r.ok, did: 'attack', killed: r.killed }
      }
      case 'EAT': {
        const r = await actionEat(cfg, bot)
        return { ok: r.ok, did: 'eat', ate: r.ate, why: r.reason }
      }
      case 'GATHER': {
        // 给采集一个短预算：决策机要频繁重新评估，不能一挖两分钟
        const isLog = action.kind === 'log'
        const r = isLog
          ? await actionGatherWood(cfg, bot, { count: action.count || 8, radius: 48, timeoutMs: 20000 })
          : await actionMine(cfg, bot, { count: action.count || 16, radius: 24, timeoutMs: 20000 })

        // 附近没有这东西 → 别原地反复找，往一个看起来能走的方向走一段
        if (r.mined === 0) {
          const ex = await exploreStep(bot, 26)
          return {
            ok: false,
            did: isLog ? 'gather_log' : 'gather_stone',
            mined: 0,
            explored: ex.explored,
            movedTo: ex.to || null,
          }
        }
        return { ok: r.ok, did: isLog ? 'gather_log' : 'gather_stone', mined: r.mined }
      }
      default:
        return { skipped: 'unknown_action', type: action.type }
    }
  }

  /** 未定义输入 → 打包成紧凑决策请求，叫醒 LLM（计划 §4） */
  function brainEscalate({ features, decision }) {
    // 🔴 节流：连续失败时会连着触发求援（实测 8 分钟内叫了 4 次，
    //    每次都要烧一次 LLM）。同一类问题 3 分钟内只叫一次。
    const now = Date.now()
    const key = String(decision.reason || '') + '|' + String(decision.rule || '')
    if (brainEscalate._last && brainEscalate._last.key === key && now - brainEscalate._last.at < 180000) {
      return
    }
    brainEscalate._last = { key, at: now }
    const brief = {
      reason: decision.reason,
      rule: decision.rule || null,
      self: {
        hp: features.hp, food: features.food, y: features.y,
        inWater: features.inWater, isNight: features.isNight, light: features.light,
      },
      inv: features.inv,
      env: { hostile: features.hostile, below: features.below, player: features.player },
      candidates: decision.candidates,
    }
    const text =
      '【Minecraft 决策请求】规则表没把握，请你决定下一步。\n' +
      JSON.stringify(brief, null, 1).slice(0, 2400) +
      '\n（用 mc_do / mc_move / mc_say 执行；不确定就先 mc_status / mc_view 看一眼）'
    steerAgents(text, '决策机求援：' + decision.reason)
    recordLog('escalate', decision.reason)
  }

  function ensureBrainInApply() {
    brainDeps = {
      cfg,
      state,
      alive,
      emit,
      log: brainLog,
      // 后端自动选择：客户端桥在线就优先用真实客户端（能看到 mod 内容/GUI），
      // 否则退回 mineflayer（香草服，路径规划更成熟）。
      ready: () => clientBridge.connected || alive(state.bot),
      backend: () => (clientBridge.connected ? 'client' : state.bot ? 'mineflayer' : 'none'),
      encode: (bot) =>
        clientBridge.connected
              ? { ...(encodeImpl || encodeClientFeatures)(clientBridge.snapshot().state || {}, base), failed: { ...goalFailed }, idleSecs: Math.floor((Date.now() - lastProductiveAt) / 1000) }
              : encodeFeatures(bot),
      exec: async (action, features) => {
        const onClient = clientBridge.connected
        // 干活前先自言自语一句（节流 25 秒，在 social.narrate 里）
        try {
          social.narrate(action)
        } catch {
          /* 说话失败不影响干活 */
        }
        const t0 = Date.now()
        let result
        try {
          result = onClient
            ? await executeClientAction(action, features)
            : await executeBrainAction(action, features)
        } catch (e) {
          result = { ok: false, error: (e && e.message) || String(e) }
        }
        // 🔴 干了正事才刷新"闲了多久"—— dig_deeper 这个冲动靠它。
        //    注意：不能看 result.ok —— idle -> WANDER 也是 ok:true，
        //    那样计时器每 tick 都被刷新，idleSecs 永远是 0，冲动永远不积累
        //    （实测就踩了这个：features.idleSecs 恒为 0）。
        //    只有真的产出东西的动作（采集/合成/挖掘/放置）才算正事。
        try {
          const PRODUCTIVE = new Set(['GATHER', 'CRAFT', 'DIG', 'MINE', 'PLACE', 'HUNT', 'FISH'])
          if (result && result.ok && PRODUCTIVE.has(String(action && action.type))) {
            lastProductiveAt = Date.now()
          }
        } catch {
          /* ignore */
        }
        // 🔴 记「这个目标连续失败几次」——决策层据此退让。
        //    以前没有这个记忆：邻近没树了还一直选砍树，人杵着不动 60 秒。
        try {
          const gkey =
            action.type === 'GATHER'
              ? action.kind === 'log'
                ? 'gather_wood'
                : 'gather_stone'
              : action.type === 'CRAFT'
                ? 'craft'
                : null
          if (gkey) {
            if (result && result.ok) goalFailed[gkey] = 0
            else goalFailed[gkey] = (goalFailed[gkey] || 0) + 1
          }
        } catch {
          /* 统计失败不影响主流程 */
        }
        // P0：落一条样本（只在客户端后端录，抽象状态来自真实快照）
        try {
          const snap = onClient ? clientBridge.snapshot().state || {} : null
          if (snap) {
            const goalType =
              action.type === 'GATHER' ? (action.kind === 'log' ? 'wood' : 'stone') : action.type === 'FLEE' ? 'idle' : 'idle'
            const enc = encodeAbstractState(snap, { type: goalType, progress: 0, elapsedMs: Date.now() - t0 })
            recorder.sample({
              encoded: enc,
              skill: 'act:' + String(action.type || '?'),
              params: action,
              outcome: result && result.ok ? 'done' : 'fail',
              tookMs: Date.now() - t0,
              extra: {
                backend: onClient ? 'client' : 'mineflayer',
                ok: result ? Boolean(result.ok) : false,
                did: result && result.did ? String(result.did) : null,
                err: result && result.error ? String(result.error).slice(0, 120) : null,
              },
            })
          }
        } catch {
          /* 记录失败绝不影响主流程 */
        }
        return result
      },
      escalate: brainEscalate,
      // 决策函数由 index.js 动态注入（brain2 带版本戳加载，避免 ESM 缓存）
      decide: (features, ctxArg) => {
        const blocked = ctxArg && ctxArg.blocked
        if (!decideImpl) return { kind: 'idle', rule: 'decide_engine_loading' }
        let goalBlocked = null
        if (blocked && blocked.size) {
          goalBlocked = new Set()
          for (const id of blocked) goalBlocked.add(String(id).replace(/^goal:/, ''))
        }
        try {
          return decideImpl(features, { blocked: goalBlocked })
        } catch (e) {
          emit('warn', `决策异常：${(e && e.message) || e}`)
          return { kind: 'idle', rule: 'decide_error' }
        }
      },
    }
    return brainDeps
  }

  // 注册时就准备好依赖：connect 之后 ensureBrain() 才能造出实例
  ensureBrainInApply()

  /* ------------------------------------------------------------ 决策机开关 --- */

  /**
   * 决策机是否该跑。
   *
   * 🔴 默认关闭（cfg.brainEnabled = false）。
   *    以前插件一加载就无条件 start()，客户端一进游戏就被自己接管键盘走起来，
   *    DSH 这边完全没有控制权 —— 这就是"形同虚设"的来源。
   *    现在必须由 DSH 调 mc_brain on 才会动。
   */
  function maybeStartBrain(reason) {
    if (!cfg.brainEnabled) {
      diag(`决策机待命（brainEnabled=false，触发点=${reason}）`)
      return false
    }
    try {
      const b = ensureBrain()
      if (!b) {
        diag('决策机未启动：brainDeps 未就绪')
        return false
      }
      b.start()
      diag(`决策机已启动（${reason}）`)
      return true
    } catch (e) {
      emit('warn', `决策机启动失败：${(e && e.message) || e}`)
      return false
    }
  }

  /** 立刻停手：松手所有按键 + 停决策循环 */
  function stopBrain(reason) {
    try {
      if (brain) brain.stop()
    } catch {
      /* 停不下来也不能抛 */
    }
    // 顺手让 mod 松开所有按键、清掉挖掘/走路目标，
    // 否则决策机停了但客户端还在按着前进键走。
    //
    // 这里的意图是"尽力而为"：客户端没响应也无所谓。所以必须显式吞掉失败 ——
    // `call()` 返回的是 Promise，`try/catch` 只拦得住同步抛错，接不住两秒后的
    // reject。之前那版没接，宿主把它当 unhandled rejection 直接 exit(1)
    // （2026-11-29 06:54 就是这么崩的，报「客户端 2000ms 内没有回报（stop）」）。
    try {
      if (clientBridge && clientBridge.connected) {
        clientBridge.call('stop', {}, 2000).catch(() => null)
      }
    } catch {
      /* 同步抛错同样无所谓 */
    }
    diag(`决策机已停止（${reason}）`)
  }

  ctx.effect(() => {
    emit('info', 'Minecraft 玩家插件已加载')
    // 客户端 mod 桥在插件加载时就起，不依赖有没有连 mineflayer ——
    // 两条后端彼此独立：香草服务器走 mineflayer，modded 客户端走这个桥。
    try {
      clientBridge.start()
    } catch (e) {
      emit('warn', `客户端桥启动失败：${(e && e.message) || e}`)
    }
    // 决策机在插件加载时就启动：它自己用 ready() 判断后端有没有就绪。
    // 不能只在 mc_connect 里启动 —— 客户端 mod 后端不需要 mineflayer 也能跑。
    try {
      recorder.start()
    } catch (e) {
      emit('warn', `样本记录启动失败：${(e && e.message) || e}`)
    }
    // 决策机在插件加载时**不自动启动** —— 由 mc_brain 显式开启。
    try {
      recorder.start()
    } catch (e) {
      emit('warn', `样本记录启动失败：${(e && e.message) || e}`)
    }
    diag('决策机待命（brainEnabled=' + Boolean(cfg.brainEnabled) + '），用 mc_brain on 开启')

    // 决策引擎：带版本戳动态加载（brain2 改了也能立刻生效，不受 ESM 缓存影响）
    void reloadDecider().then((r) => {
      if (r.ok) diag(`决策引擎已加载 v${r.stamp}`)
      else emit('warn', `决策引擎加载失败：${r.error}`)
    })
    return () => {
      try {
        recorder.stop()
      } catch {
        /* ignore */
      }
      try {
        brain?.stop()
      } catch {
        /* ignore */
      }
      try {
        clientBridge.stop()
      } catch {
        /* ignore */
      }
      try {
        disconnect()
      } catch {
        /* ignore */
      }
    }
  }, 'mcplayer.init')

  // 记住 agent —— steer 叫醒必须拿到它
  for (const ev of ['agent/created', 'agent/session-start']) {
    try {
      ctx.effect(
        () => ctx.on(ev, (payload = {}) => rememberAgent(payload && payload.agent)),
        'mcplayer.agent.' + ev.replace(/[^a-z]/gi, '_'),
      )
    } catch {
      /* 宿主没有这个事件就跳过 */
    }
  }
  // ⚠️ agent/pre-step 是 cordis 的 waterfall 事件：不调用 next() 会否决整条链，
  //    宿主 agent-loop 会拿到 undefined 然后在 decision.kind 上抛错 —— 整个会话对话全挂。
  //    所以这里无论成功失败都必须交棒。
  try {
    ctx.effect(
      () =>
        ctx.on('agent/pre-step', (payload = {}, next) => {
          try {
            if (payload && payload.agent) rememberAgent(payload.agent)
          } catch {
            /* 记住 agent 失败不能带崩这一轮 */
          }
          return typeof next === 'function' ? next() : undefined
        }),
      'mcplayer.agent.prestep',
    )
  } catch {
    /* 老宿主没有这条瀑布 */
  }

  if (ctx.systemPrompt) {
    ctx.effect(
      () =>
        ctx.systemPrompt.section({
          name: 'mc-player',
          order: 10280,
          text: [
            '【Minecraft 玩家】',
            '你有一个真的 Minecraft 角色（mineflayer 机器人）。当玩家要求进游戏、看地形、走动、挖矿、砍树时用它：',
            '· `mc_connect` 连服务器（默认 127.0.0.1:25565，离线账户）。',
            '· `mc_view` 拿俯视地图与目视方块 —— 判断地形用这个，不要凭想象。',
            '· `mc_status` 拿坐标、血量、饥饿、背包。',
            '· `mc_move` 走到坐标或玩家。',
            '· `mc_do` 执行语义动作：gather_wood / mine / attack / eat。它内部会自己寻路、挖、重试，',
            '  一次调用就会把整件事做完，不需要你一步一步来。',
            '规则：',
            '1. 位置、背包、方块名一律以工具返回为准，不要编造。',
            '2. 判断方块先 `mc_view` 或 `mc_scan`，不同版本方块名不同。',
            '3. 卡住（stagnation）时换目标或换方向，不要原地连试。',
            '4. 掉出世界（Y 很低）要立刻报告，不要继续挖。',
          ].join('\n'),
        }),
      'mcplayer.prompt',
    )
  }

  ctx.inject(['tools'], (child) => {
    diag(`ctx.inject(['tools']) 回调已触发；child.tools = ${Boolean(child.tools)}`)
    loadDefineTool(emit)
      .then((defineTool) => {
        diag(`defineTool 结果: ${typeof defineTool}`)
        if (typeof defineTool !== 'function') {
          emit('warn', '没找到 @deepseek-ai/dsh-tools，跳过工具注册')
          diag('跳过工具注册（defineTool 不可用）')
          return
        }

        const connectTool = defineTool({
          name: 'mc_connect',
          description:
            '连接 Minecraft 服务器，让游戏里出现一个可操控的角色（mineflayer 机器人，离线账户）。' +
            '连上后返回值含真实版本、坐标与寻路是否可用。重复调用不会重复连接。',
          parameters: {
            host: { type: 'string', description: '服务器地址，默认用配置里的 defaultHost' },
            port: { type: 'number', description: '端口，默认 25565' },
            username: { type: 'string', description: '游戏内名字，默认 DSHAgent' },
            version: { type: 'string', description: 'MC 版本，默认 1.21.1；连不上时再考虑改' },
          },
          output: textOut(),
          async execute(args) {
            const r = await connect(cfg, { ...args, emit })
            return JSON.stringify(r, null, 2)
          },
        })

        const disconnectTool = defineTool({
          name: 'mc_disconnect',
          description: '断开 Minecraft 连接并关掉游戏里的角色。',
          parameters: {},
          output: textOut(),
          async execute() {
            return JSON.stringify(disconnect(), null, 2)
          },
        })

        const clientTool = createClientTool({ defineTool, textOut, clientBridge })

        const sayTool = defineTool({
          name: 'mc_say',
          description:
            '在游戏内公屏说一句话（等同于玩家按 T 打字）。陪玩时用它回话。' +
            '注意：游戏内只发纯文本，链接和图片留在会话窗口。',
          parameters: {
            message: { type: 'string', description: '要说的话，尽量短', required: true },
          },
          output: textOut(),
          async execute(args) {
            const bot = state.bot
            if (!alive(bot)) return JSON.stringify({ ok: false, error: '未连接' }, null, 2)
            const text = String(args.message || '').slice(0, 250)
            if (!text) return JSON.stringify({ ok: false, error: '空消息' }, null, 2)
            bot.chat(text)
            recordLog('say', text)
            return JSON.stringify({ ok: true, said: text }, null, 2)
          },
        })

        const brainTool = defineTool({
          name: 'mc_brain',
          description:
            '决策机的开关。默认**关闭** —— 机器人不会自己行动，必须你显式开启。' +
            'on=开始自主行动（会自己走路/挖矿/合成），off=立刻停手并松开按键，status=看状态。',
          parameters: {
            action: {
              type: 'string',
              enum: ['status', 'on', 'off'],
              description: 'status 查看，on 开始自主行动，off 立刻停手',
              required: true,
            },
          },
          output: textOut(),
          async execute(args) {
            const a = String(args.action || 'status')
            if (a === 'on') {
              cfg.brainEnabled = true
              const started = maybeStartBrain('mc_brain')
              return JSON.stringify(
                { ok: started, brainEnabled: cfg.brainEnabled, running: Boolean(started), backend: brainDeps ? brainDeps.backend() : 'none' },
                null,
                2,
              )
            }
            if (a === 'off') {
              cfg.brainEnabled = false
              stopBrain('mc_brain')
              return JSON.stringify({ ok: true, brainEnabled: false, running: false }, null, 2)
            }
            return JSON.stringify(
              {
                ok: true,
                brainEnabled: Boolean(cfg.brainEnabled),
                backend: brainDeps ? brainDeps.backend() : 'none',
                stats: brain ? brain.stats : null,
                hint: '要让它自己动，调 mc_brain {action:"on"}',
              },
              null,
              2,
            )
          },
        })

        /**
         * 任务层：带参数的任务，全部交给客户端里的 Baritone 执行。
         *
         * 为什么这层重要：单步工具（mc_move/mc_do）做不了"挖到 16 个为止"，
         * 而决策机（mc_brain）是自己决定干什么、你插不上话。
         * 中间缺的就是这一层。
         */
        const taskTool = defineTool({
          name: 'mc_task',
          description:
            '给机器人下一个**带参数的任务**，由客户端里的 Baritone 执行（寻路/挖矿/跟随全部成熟实现）。\n' +
            '· goto — 走到坐标（x z 必填，y 可选）\n' +
            '· mine — 采集方块直到"额外获得 count 个"（block 支持简写 log/stone）\n' +
            '· follow — 一直跟着某个玩家\n' +
            '· come — 走到某个玩家身边\n' +
            '· stop — 停下所有任务\n' +
            '· status — 看当前在哪、在不在动',
          parameters: {
            kind: {
              type: 'string',
              enum: ['goto', 'mine', 'follow', 'come', 'stop', 'status', 'setbase', 'base', 'hunt'],
              description: '任务类型',
              required: true,
            },
            x: { type: 'number', description: 'goto 的 X' },
            y: { type: 'number', description: 'goto 的 Y（可选）' },
            z: { type: 'number', description: 'goto 的 Z' },
            block: { type: 'string', description: 'mine 的方块（log / stone / iron_ore …）' },
            count: { type: 'number', description: 'mine 想额外获得多少个' },
            player: { type: 'string', description: 'follow / come 的目标玩家名' },
          },
          output: textOut(),
          async execute(args) {
            if (!clientBridge.connected) {
              return JSON.stringify({ ok: false, error: '客户端未连接（需要 modded 客户端在跑）' }, null, 2)
            }
const kind = String(args.kind || 'status')
            // 基地是插件自己的概念，不下发给 mod
            if (kind === 'setbase') {
              const st = clientBridge.snapshot().state || {}
              const p = st.player || {}
              if (!Number.isFinite(p.x) || !Number.isFinite(p.z)) {
                return JSON.stringify({ ok: false, error: '读不到客户端坐标' }, null, 2)
              }
              saveBase({ x: p.x, y: p.y, z: p.z, at: Date.now() })
              return JSON.stringify({ ok: true, base, hint: '当前位置已设为基地' }, null, 2)
            }
            if (kind === 'base') {
              return JSON.stringify(
                { ok: true, base, hint: '用 mc_task {kind:"setbase"} 把当前位置设为基地' },
                null,
                2,
              )
            }
if (kind === 'hunt') {
              const r = await executeClientAction({ type: 'HUNT' }, {})
              return JSON.stringify(r, null, 2)
            }
            const params = { kind }
            for (const k of ['block', 'player']) {
              if (args[k] !== undefined) params[k] = String(args[k])
            }
            for (const k of ['x', 'y', 'z', 'count']) {
              if (args[k] !== undefined) params[k] = Number(args[k])
            }
            try {
              const r = await clientBridge.call('task', params, 8000)
              return JSON.stringify(r, null, 2)
            } catch (e) {
              return JSON.stringify({ ok: false, error: (e && e.message) || String(e) }, null, 2)
            }
          },
        })

        /**
         * 合成：自动补齐前置材料。
         * 例：要木镐 → 先补木板（原木→木板），再补木棍（木板→木棍），最后合成木镐。
         */
        const craftTool = defineTool({
          name: 'mc_craft',
          description:
            '合成物品，**自动补齐前置材料**（原木→木板→木棍→工具）。走服务端权威合成。\n' +
            '例：mc_craft {item:"wooden_pickaxe"} 会自己先做木板和木棍。',
          parameters: {
            item: {
              type: 'string',
              description: '物品 id，如 crafting_table / stick / wooden_pickaxe / stone_pickaxe / torch',
              required: true,
            },
            count: { type: 'number', description: '合成几次，默认 1' },
          },
          output: textOut(),
          async execute(args) {
            const item = String(args.item || '').replace('minecraft:', '')
            if (!item) return JSON.stringify({ ok: false, error: 'item 为空' }, null, 2)
            if (!clientBridge.connected) {
              return JSON.stringify({ ok: false, error: '客户端未连接' }, null, 2)
            }
            const r = await executeClientAction(
              { type: 'CRAFT', item, count: Number(args.count) || 1 },
              {},
            )
            return JSON.stringify(r, null, 2)
          },
        })

        const statusTool = defineTool({
          name: 'mc_status',
          description: '读角色当前状态：坐标、血量、饥饿、游戏时间、维度、在线玩家、背包、最近事件。',
          parameters: {},
          output: textOut(),
          async execute() {
            if (!alive(state.bot)) {
              return JSON.stringify(
                { connected: false, lastError: state.lastError, hint: '先调用 mc_connect' },
                null,
                2,
              )
            }
            return JSON.stringify(statusSnapshot(state.bot), null, 2)
          },
        })

        const viewTool = defineTool({
          name: 'mc_view',
          description:
            '看周围地形：返回一张自上而下的字符地图（上方是北）和角色正对着的方块。' +
            '判断地形、找树、找水、找矿石都用它；返回的是真实方块，不是想象。',
          parameters: {
            radius: { type: 'number', description: '半径格数，默认 16，最大 40' },
            scan: { type: 'boolean', description: '是否额外附一份附近方块清单，默认 false' },
          },
          output: textOut(),
          async execute(args) {
            const bot = state.bot
            if (!alive(bot)) return JSON.stringify({ connected: false, hint: '先调用 mc_connect' }, null, 2)
            const radius = Math.max(4, Math.min(40, Number(args.radius) || cfg.viewRadius))
            const rows = await renderMap(bot, radius)
            const facing = bot.blockAtCursor ? bot.blockAtCursor(6) : null
            const out = [
              `坐标 ${bot.entity.position.x.toFixed(1)}, ${bot.entity.position.y.toFixed(1)}, ${bot.entity.position.z.toFixed(1)}`,
              `半径 ${radius} 格（上方=北，行距 2 格）`,
              '',
              ...rows,
              '',
              GLYPH_LEGEND,
              facing ? `正对着：${facing.name} @ ${JSON.stringify(facing.position)}` : '正对着：无',
            ]
            if (args.scan) {
              const list = await nearbyBlocks(bot, Math.min(radius, 12), null, 20)
              out.push('', '附近方块：')
              for (const b of list) out.push(`  ${b.name} ×${b.count}  最近 ${b.nearestDistance.toFixed(1)} 格`)
            }
            return out.join('\n')
          },
        })

        const scanTool = defineTool({
          name: 'mc_scan',
          description:
            '按名字扫附近方块，返回每种方块的数量、最近距离和最近坐标。' +
            '要确认「这是不是桦木 / 这附近有没有铁矿」时用它 —— 方块名是硬数据。',
          parameters: {
            block: { type: 'string', description: '方块名（如 oak_log、iron_ore）。留空则列全部' },
            radius: { type: 'number', description: '半径格数，默认 16，最大 32' },
            limit: { type: 'number', description: '最多返回几种，默认 20' },
          },
          output: textOut(),
          async execute(args) {
            const bot = state.bot
            if (!alive(bot)) return JSON.stringify({ connected: false, hint: '先调用 mc_connect' }, null, 2)
            const radius = Math.max(2, Math.min(32, Number(args.radius) || cfg.viewRadius))
            const re = args.block ? new RegExp(`^${String(args.block)}$`) : null
            const list = await nearbyBlocks(bot, radius, re, Number(args.limit) || 20)
            return JSON.stringify({ radius, blocks: list }, null, 2)
          },
        })

        const moveTool = defineTool({
          name: 'mc_move',
          description:
            '走到指定坐标或某个玩家身边。内部用寻路，遇到卡住会在停滞阈值内放弃并返回原因，不会无限重试。',
          parameters: {
            x: { type: 'number', description: '目标 X' },
            y: { type: 'number', description: '目标 Y' },
            z: { type: 'number', description: '目标 Z' },
            player: { type: 'string', description: '走到这个玩家身边（与 x/y/z 二选一）' },
            timeoutMs: { type: 'number', description: '超时毫秒，默认 60000' },
          },
          output: textOut(),
          async execute(args) {
            const bot = state.bot
            if (!alive(bot)) return JSON.stringify({ connected: false, hint: '先调用 mc_connect' }, null, 2)
            brain?.pause(20000) // 模型正在直接操作，决策机让路
            const timeoutMs = Math.max(3000, Number(args.timeoutMs) || 60000)
            if (args.player) {
              const target = bot.players?.[args.player]?.entity
              if (!target) {
                return JSON.stringify(
                  { ok: false, reason: 'player_not_found', players: Object.keys(bot.players || {}) },
                  null,
                  2,
                )
              }
              const tp = target.position
              const r = await gotoPoint(cfg, bot, tp.x, tp.y, tp.z, timeoutMs)
              return JSON.stringify(r, null, 2)
            }
            if (typeof args.x !== 'number' || typeof args.z !== 'number') {
              return JSON.stringify({ ok: false, reason: 'missing_target' }, null, 2)
            }
            const y = typeof args.y === 'number' ? args.y : Math.floor(bot.entity.position.y)
            const r = await gotoPoint(cfg, bot, args.x, y, args.z, timeoutMs)
            return JSON.stringify(r, null, 2)
          },
        })

        const doTool = defineTool({
          name: 'mc_do',
          description:
            '执行一个语义动作，一次调用办完整件事（内部自己寻路、挖、捡、重试）：\n' +
            '· gather_wood — 砍树，count 个原木\n' +
            '· mine — 挖方块，count 个（block 留空=挖石头类）\n' +
            '· attack — 打最近的怪，count 只\n' +
            '· eat — 吃东西回饥饿\n' +
            '· pickup — 捡起附近掉落物\n' +
            '挖和砍都会自动捡掉落物。返回实际完成数量与失败原因。',
          parameters: {
            action: {
              type: 'string',
              description: 'gather_wood / mine / attack / eat',
              required: true,
            },
            count: { type: 'number', description: '数量，默认 gather_wood=8、mine=8、attack=1' },
            block: { type: 'string', description: 'mine 用的方块名（如 iron_ore）' },
            radius: { type: 'number', description: '搜索半径，默认 16~32' },
            timeoutMs: { type: 'number', description: '超时毫秒，默认用配置的 actionTimeoutMs' },
          },
          output: textOut(),
          async execute(args) {
            const bot = state.bot
            if (!alive(bot)) return JSON.stringify({ connected: false, hint: '先调用 mc_connect' }, null, 2)
            brain?.pause(30000) // 模型正在直接操作，决策机让路，别抢控制权
            const action = String(args.action || '').trim()
            let result
            if (action === 'gather_wood') result = await actionGatherWood(cfg, bot, args)
            else if (action === 'mine') result = await actionMine(cfg, bot, args)
            else if (action === 'attack') result = await actionAttack(cfg, bot, args)
            else if (action === 'eat') result = await actionEat(cfg, bot)
            else if (action === 'pickup') result = await actionPickup(cfg, bot, args)
            else return JSON.stringify({ ok: false, reason: `未知动作 ${action}` }, null, 2)
            return JSON.stringify({ action, ...result }, null, 2)
          },
        })

        child.effect(() => child.tools.register(clientTool), 'mcplayer.tool.client')
        child.effect(() => child.tools.register(sayTool), 'mcplayer.tool.say')
        child.effect(() => child.tools.register(connectTool), 'mcplayer.tool.connect')
        child.effect(() => child.tools.register(disconnectTool), 'mcplayer.tool.disconnect')
        child.effect(() => child.tools.register(statusTool), 'mcplayer.tool.status')
        child.effect(() => child.tools.register(viewTool), 'mcplayer.tool.view')
        child.effect(() => child.tools.register(scanTool), 'mcplayer.tool.scan')
        child.effect(() => child.tools.register(moveTool), 'mcplayer.tool.move')
        child.effect(() => child.tools.register(doTool), 'mcplayer.tool.do')
        child.effect(() => child.tools.register(brainTool), 'mcplayer.tool.brain')
        child.effect(() => child.tools.register(taskTool), 'mcplayer.tool.task')
        child.effect(() => child.tools.register(craftTool), 'mcplayer.tool.craft')

        emit('info', '已注册工具：mc_connect / mc_disconnect / mc_status / mc_view / mc_scan / mc_move / mc_do / mc_brain / mc_task / mc_craft')
      })
      .catch((e) => emit('warn', `工具注册失败：${(e && e.message) || e}`))
  })

  /* ------------------- 社交：让它注意到人、会说人话 ------------------- */
  // 「没劲」的根因是它是个哑巴机器人。这里给它最小的存在感：
  //   · 有人上线 → 打招呼
  //   · 没人时偶尔自言自语（正在干什么）
  /** 自言自语台词表：按动作类型分，随机挑一句 */
  const NARRATION = {
    GATHER: (a) =>
      a && a.kind === 'log'
        ? ['去砍点木头', '再找几棵树', '木头不太够了', '这附近还有树吗']
        : ['挖点石头', '找块石头挖', '石料再攒点', '这把镐子还好用'],
    CRAFT: (a) => [`做${a && a.item ? String(a.item).replace(/_/g, ' ') : '点东西'}`, '该合成点东西了', '先做个工具'],
    FLEE: () => ['跑！', '有点危险，撤', '先躲一下'],
    ATTACK: () => ['打它', '干掉这个', '别过来'],
    EAT: () => ['吃点东西', '饿了'],
    FOLLOW_PLAYER: () => ['我跟着你', '来了', '你走我就走'],
    SURFACE: () => ['上去了', '先出洞'],
    WANDER: () => ['随便走走', '四处看看', '这边好像没来过', '找找有什么'],
  };
  const social = {
    known: new Set(),
    lastSayAt: 0,
    say(text) {
      const now = Date.now()
      if (now - this.lastSayAt < 4000) return // 别刷屏
      if (!clientBridge.connected) return
      this.lastSayAt = now
      clientBridge.call('say', { text: String(text).slice(0, 120) }, 4000).catch(() => null)
      emit('info', `[它说] ${text}`)
    },

    /**
     * 自言自语：干活时偶尔说一句。
     *
     * 为什么要它：沉默的机器人看起来像脚本 —— 会走路、会挖矿，但"没人在里面"。
     * 一句话就能改变观感，而且这句是**关于她正在做的事**，不是随机台词。
     *
     * 节流 25 秒一次，避免公屏刷屏。
     */
    lastNarrateAt: 0,
    narrate(action) {
      const now = Date.now()
      if (now - this.lastNarrateAt < 25000) return
      const t = action && action.type
      const pool = typeof NARRATION[t] === 'function' ? NARRATION[t](action) : NARRATION[t]
      if (!pool || !pool.length) return
      this.lastNarrateAt = now
      this.say(pool[Math.floor(Math.random() * pool.length)])
    },

    lastChatAt: 0,
    lastWakeAt: 0,
    tick() {
      const snap = clientBridge.snapshot()
      const st = (snap && snap.state) || {}
      const me = (st.player && st.player.name) || ''
      const names = new Set(((st.players) || []).map((p) => p && p.name).filter(Boolean))
      for (const n of names) {
        if (n === me) continue
        if (!this.known.has(n)) {
          this.known.add(n)
          this.say(`哟 ${n}，来了啊`)
        }
      }
      for (const n of [...this.known]) if (!names.has(n)) this.known.delete(n)
      this.tickChat(st, me)
      this.tickVitals(st)
    },

    /**
     * 伤势 / 死亡 / 饿 —— 真实客户端模式下没有 mineflayer 的事件回调，
     * 只能从每 3 秒一次的状态上报里做边沿检测。
     *
     * 为什么要叫醒：被怪围住时"站着不动"是最假的表现。真人在挨打时会立刻反应。
     */
    lastHp: null,
    lastFood: null,
    lastHurtAt: 0,
    lastDeadAt: 0,
    lastHungryAt: 0,
    tickVitals(st) {
      const p = (st && st.player) || {}
      const hp = Number(p.health)
      const food = Number(p.food)
      if (!Number.isFinite(hp) || !p.name) return
      const now = Date.now()
      const prevHp = this.lastHp
      const prevFood = this.lastFood
      this.lastHp = hp
      this.lastFood = food
      if (prevHp === null) return
      if (hp <= 0 && prevHp > 0 && now - this.lastDeadAt > 20000) {
        this.lastDeadAt = now
        watch.record('我死了。先看清楚掉了什么、重生在哪，再决定接下来做什么。')
        watch.schedule(cfg)
        return
      }
      if (prevHp - hp >= 1 && now - this.lastHurtAt > 10000) {
        this.lastHurtAt = now
        watch.record(
          `我受伤了：血量 ${Math.round(prevHp)} → ${Math.round(hp)}。附近可能有怪，先看清楚再决定打还是跑。`,
        )
        watch.schedule(cfg)
      }
      if (
        Number.isFinite(food) &&
        food <= 6 &&
        now - this.lastHungryAt > 90000 &&
        (prevFood === null || food <= prevFood)
      ) {
        this.lastHungryAt = now
        watch.record(`我饿了（饱食度 ${Math.round(food)}）。手上有什么吃的？没有就得想办法弄点。`)
        watch.schedule(cfg)
      }
    },

    /**
     * 听到人说话 → 把 DSH 里的模型叫醒，让它决定做什么。
     *
     * 这就是“听懂”的入口：不是我去匹配关键词，是让模型读原句 + 当前状态。
     * 第一次 tick 只记时间戳，不重放历史（否则一启动就被一堆老消息淹没）。
     */
    tickChat(st, me) {
      const now = Date.now()
      const lines = Array.isArray(st.chat) ? st.chat : []
      if (!this.lastChatAt) {
        this.lastChatAt = now
        return
      }
      const fresh = lines.filter((l) => Number(l.at) > this.lastChatAt)
      if (!fresh.length) return
      this.lastChatAt = now
      // 只处理“人说的话”，形如 `<名字> 内容`；系统消息（加入/死亡/成就）跳过
      for (const l of fresh) {
        const m = /^<([^>]{1,32})>\s*(.+)$/.exec(String(l.text || ''))
        if (!m) continue
        const who = m[1]
        let what = m[2]
        const isSelf = who === me
        // 自己打的字默认不回，但 `!` 开头是有意下的指令（也方便不找第二个人自测）
        if (isSelf) {
          const bang = /^[!！]\s*(.+)$/.exec(what)
          if (!bang) continue
          what = bang[1]
          // 🔴 游戏内配置指令（!config / !set / !brain / !owner）由 mod 自己处理，
          //    DSH 不该被叫醒 —— 否则每敲一行 `!set xxx` 都烧一次 LLM。
          //    （实测：连续测三条配置指令，DSH 被唤醒三次）
          if (/^(config|set|brain|owner|why|goal)\b/i.test(what)) continue
        }
        if (now - this.lastWakeAt < 2000) continue // 别连环叫醒
        this.lastWakeAt = now
        const p = st.player || {}
        const brief = {
          玩家: isSelf ? '（自己下的指令）' : who,
          原话: what,
          我在: {
            x: Math.round(p.x || 0),
            y: Math.round(p.y || 0),
            z: Math.round(p.z || 0),
            hp: p.health,
            food: p.food,
            yaw: p.yaw,
          },
          背包: ((st.inventory) || []).slice(0, 12).map((i) => `${String(i.item).replace('minecraft:', '')}×${i.count}`),
          附近方块: (((st.blocks || {}).near) || []).slice(0, 8).map((b) => `${String(b.id).replace('minecraft:', '')}@${b.d}`),
          附近实体: ((st.entities) || []).slice(0, 8).map((e) => `${String(e.type).replace('minecraft:', '')}@${Math.round(e.dist)}`),
        }
        steerAgents(
          '【游戏里有人对你说话】\n' +
            JSON.stringify(brief, null, 1) +
            '\n\n你需要理解这句话并真的在游戏里做出来。' +
            '可用的原语：mc_client（state/say/look/walk/digNearest/attack/containerOpen/...）、' +
            'mc_task（goto/mine/follow/come/stop/hunt）、mc_craft。' +
            '先看一眼状态再动手，做完用世界变化确认（背包/方块），不要只看命令是否 ok。' +
            '做完在游戏里回一句话（mc_client say）。',
          `玩家说：${what.slice(0, 40)}`,
        )
        emit('info', `[听到] ${who}: ${what}`)
      }
    },
  }

  ctx.effect(() => {
    const t = setInterval(() => {
      try {
        social.tick()
      } catch {
        /* 社交不该影响主流程 */
      }
    }, 3000)
    return () => clearInterval(t)
  })
  // 面板用的同源接口
  diag(`准备注册面板接口：webServer=${typeof ctx.webServer} BASE=${API_BASE}`)
  try {
    ctx.effect(
      () => {
        const ret = ctx.webServer.register({
          kind: 'prefix',
          path: API_BASE,
          handler: async (req, res) => {
            diag('面板接口收到请求: ' + String(req.url || ''))
          const method = (req.method || 'GET').toUpperCase()
          const url = String(req.url || '')
          const query = url.includes('?') ? new URLSearchParams(url.slice(url.indexOf('?') + 1)) : new URLSearchParams()
          const sub = url.split('?')[0].slice(API_BASE.length).replace(/^\/+/, '').replace(/\/+$/, '')

          try {
            if (sub === 'status') {
              const bot = state.bot
              const snap = alive(bot) ? statusSnapshot(bot) : { connected: false, lastError: state.lastError }
              return sendJson(res, 200, {
                ok: true,
                bot: snap,
                events: state.events.slice(-12),
                client: clientBridge.snapshot(),
                brain: brain
                  ? {
                      stats: brain.stats,
                      backend: brainDeps && brainDeps.backend ? brainDeps.backend() : 'none',
                      lastDecision: brain.lastDecision
                        ? { kind: brain.lastDecision.kind, rule: brain.lastDecision.rule, reason: brain.lastDecision.reason, at: brain.lastDecision.at }
                        : null,
                      pausedFor: Math.max(0, Math.round((brain.pausedUntil - Date.now()) / 1000)),
                    }
                  : null,
                config: {
                  defaultHost: cfg.defaultHost,
                  defaultPort: cfg.defaultPort,
                  defaultUsername: cfg.defaultUsername,
                },
              })
            }

            if (sub === 'accounts' || sub.startsWith('accounts/')) {
              // 账户库：列表 / 新增（离线、皮肤站）/ 删除
              try {
                const mod = await import('./accounts.mjs')
                if (!stateAccounts) stateAccounts = new mod.AccountStore(DATA_DIR)
                const st = stateAccounts
                if (sub === 'accounts' && method === 'GET') {
                  return sendJson(res, 200, { ok: true, accounts: st.list(), servers: st.data.authServers })
                }
                if (sub === 'accounts/offline' && method === 'POST') {
                  const b = await readJsonBody(req)
                  try {
                    const acc = st.addOffline(b.name)
                    return sendJson(res, 200, { ok: true, account: acc })
                  } catch (e) {
                    return sendJson(res, 400, { ok: false, error: (e && e.message) || String(e) })
                  }
                }
                if (sub === 'accounts/yggdrasil' && method === 'POST') {
                  const b = await readJsonBody(req)
                  try {
                    const acc = await st.addYggdrasil({
                      server: b.server,
                      username: b.username,
                      password: b.password,
                    })
                    return sendJson(res, 200, { ok: true, account: acc })
                  } catch (e) {
                    // 登录失败要说清原因（账号密码错 / 服务器不通 / 没角色）
                    return sendJson(res, 400, { ok: false, error: (e && e.message) || String(e) })
                  }
                }
                if (sub.startsWith('accounts/remove/') && method === 'POST') {
                  const id = decodeURIComponent(sub.slice('accounts/remove/'.length))
                  return sendJson(res, 200, { ok: st.remove(id) })
                }
                return sendJson(res, 404, { ok: false, error: '未知的账户接口' })
              } catch (e) {
                return sendJson(res, 500, { ok: false, error: (e && e.message) || String(e) })
              }
            }

            if (sub === 'launch' || sub === 'launch/save') {
              // 启动配置：面板上改账号/世界/bat，启动器读同一份
              try {
                const { loadLaunchConfig, saveLaunchConfig, missingFields, DEFAULT_LAUNCH } =
                  await import('./launch-config.mjs')
                if (method === 'POST' || sub === 'launch/save') {
                  const body = await readJsonBody(req)
                  const saved = saveLaunchConfig(DATA_DIR, body || {})
                  return sendJson(res, 200, {
                    ok: true,
                    saved: true,
                    config: saved,
                    missing: missingFields(saved),
                  })
                }
                const cur = loadLaunchConfig(DATA_DIR)
                return sendJson(res, 200, {
                  ok: true,
                  config: cur,
                  defaults: DEFAULT_LAUNCH,
                  missing: missingFields(cur),
                })
              } catch (e) {
                return sendJson(res, 500, { ok: false, error: (e && e.message) || String(e) })
              }
            }

            if (sub === 'view') {
              const bot = state.bot
              if (!alive(bot)) return sendJson(res, 200, { ok: false, error: '未连接' })
              const radius = Math.max(4, Math.min(40, Number(query.get('r')) || cfg.viewRadius))
              const rows = await renderMap(bot, radius)
              return sendJson(res, 200, {
                ok: true,
                radius,
                rows,
                legend: GLYPH_LEGEND,
                position: { x: +bot.entity.position.x.toFixed(1), y: +bot.entity.position.y.toFixed(1), z: +bot.entity.position.z.toFixed(1) },
              })
            }

            if (sub === 'connect' && method === 'POST') {
              const raw = await readBody(req)
              let p = {}
              try { p = JSON.parse(raw || '{}') } catch { /* 允许空 */ }
              const r = await connect(cfg, {
                host: p.host || cfg.defaultHost,
                port: p.port || cfg.defaultPort,
                username: p.username || cfg.defaultUsername,
                version: p.version || cfg.defaultVersion,
                emit,
              })
              return sendJson(res, 200, { ok: true, result: r })
            }

            if (sub === 'disconnect' && method === 'POST') {
              return sendJson(res, 200, { ok: true, result: disconnect() })
            }

            if (sub === 'say' && method === 'POST') {
              const bot = state.bot
              if (!alive(bot)) return sendJson(res, 200, { ok: false, error: '未连接' })
              const raw = await readBody(req)
              let p = {}
              try { p = JSON.parse(raw || '{}') } catch { /* 允许空 */ }
              const text = String(p.message || '').slice(0, 250)
              if (!text) return sendJson(res, 400, { ok: false, error: '空消息' })
              bot.chat(text)
              recordLog('say', text)
              return sendJson(res, 200, { ok: true, said: text })
            }

            if (sub === 'action' && method === 'POST') {
              const bot = state.bot
              if (!alive(bot)) return sendJson(res, 200, { ok: false, error: '未连接' })
              const raw = await readBody(req)
              let p = {}
              try { p = JSON.parse(raw || '{}') } catch { /* 允许空 */ }
              const action = String(p.action || '')
              let result
              if (action === 'stop') {
                try { bot.pathfinder?.setGoal(null) } catch { /* ignore */ }
                result = { ok: true, stopped: true }
              } else if (action === 'gather_wood') result = await actionGatherWood(cfg, bot, p)
              else if (action === 'mine') result = await actionMine(cfg, bot, p)
              else if (action === 'attack') result = await actionAttack(cfg, bot, p)
              else if (action === 'eat') result = await actionEat(cfg, bot, p)
              else if (action === 'pickup') result = await actionPickup(cfg, bot, p)
              else return sendJson(res, 400, { ok: false, error: `未知动作 ${action}` })
              return sendJson(res, 200, { ok: true, action, result })
            }

            return sendJson(res, 404, { ok: false, error: 'not found' })
          } catch (err) {
            emit('warn', `面板接口出错：${(err && err.message) || err}`)
            return sendJson(res, 500, { ok: false, error: String((err && err.message) || err) })
          }
          },
        })
        diag('面板接口注册调用返回: ' + typeof ret)
        return typeof ret === 'function' ? ret : () => {}
      },
      'mcplayer.routes',
    )
    diag('面板接口 effect 已挂上')
  } catch (e) {
    diag('面板接口注册抛错: ' + ((e && e.stack) || e))
    emit('warn', `面板接口注册失败：${(e && e.message) || e}`)
  }
}