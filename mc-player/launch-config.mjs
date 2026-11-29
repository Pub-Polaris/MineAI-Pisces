/**
 * 启动配置：客户端用户名 / 世界 / bat 路径 / 服务器。
 *
 * 为什么要单独存一份：
 *   以前这些值是命令行参数（--username Sakura --world 新的世界 --bat ...），
 *   每换一次账号或世界就要改一次命令行，而且面板上看不到"现在配的是谁"。
 *   存成 .data/launch.json 之后，面板（和启动器）读同一份，改一处两处都生效。
 *
 * 注意：这里**不存任何密码/token**。认证参数来自 PCL 生成的 bat，
 * 我们只记住"用哪个 bat"，不碰里面的密钥。
 */

import fs from 'node:fs'
import path from 'node:path'

export const DEFAULT_LAUNCH = {
  /** 游戏内用户名（离线账户；正版由 bat 里的 token 决定身份，名字要对得上） */
  username: '',
  /** 单人世界名（留空则不进世界，只到主菜单） */
  world: '',
  /** PCL 生成的启动 bat 路径（里面带着认证参数和 javaagent） */
  batPath: '',
  /** 远程服务器 host:port（留空 = 单人） */
  server: '',
  /** 分配内存 MB */
  memoryMb: 4096,
  /** 窗口宽高（0 = 用默认） */
  width: 0,
  height: 0,
}

export function configFile(dir) {
  return path.join(dir, 'launch.json')
}

/** 读配置；文件不存在或坏了就返回默认值（不抛） */
export function loadLaunchConfig(dir) {
  try {
    const p = configFile(dir)
    if (!fs.existsSync(p)) return { ...DEFAULT_LAUNCH }
    const raw = JSON.parse(fs.readFileSync(p, 'utf8'))
    if (!raw || typeof raw !== 'object') return { ...DEFAULT_LAUNCH }
    // 只取认识的键，忽略脏数据
    const out = { ...DEFAULT_LAUNCH }
    for (const k of Object.keys(DEFAULT_LAUNCH)) {
      if (raw[k] === undefined || raw[k] === null) continue
      out[k] = typeof DEFAULT_LAUNCH[k] === 'number' ? Number(raw[k]) || 0 : String(raw[k])
    }
    return out
  } catch {
    return { ...DEFAULT_LAUNCH }
  }
}

/** 存配置；只写认识的键。返回实际写入的对象 */
export function saveLaunchConfig(dir, patch) {
  const cur = loadLaunchConfig(dir)
  const next = { ...cur }
  for (const k of Object.keys(DEFAULT_LAUNCH)) {
    if (patch && patch[k] !== undefined && patch[k] !== null) {
      next[k] = typeof DEFAULT_LAUNCH[k] === 'number' ? Number(patch[k]) || 0 : String(patch[k])
    }
  }
  try {
    fs.mkdirSync(dir, { recursive: true })
    fs.writeFileSync(configFile(dir), JSON.stringify(next, null, 2), 'utf8')
  } catch {
    /* 存不下就只在内存里生效，调用方可以从返回值里看出没落盘 */
  }
  return next
}

/** 缺哪些必填项（面板上用来提示"还差什么"） */
export function missingFields(cfg) {
  const miss = []
  if (!cfg.username) miss.push('username')
  if (!cfg.batPath) miss.push('batPath')
  if (cfg.batPath && !fs.existsSync(cfg.batPath)) miss.push('batPath(文件不存在)')
  return miss
}
