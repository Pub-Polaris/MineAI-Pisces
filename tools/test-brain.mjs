/**
 * brain 层单测（纯 Java，不依赖 Minecraft）。
 *
 * 和 tools/test-astar.mjs 一个套路：javac 编译 + 直接跑 main。
 * 为什么不接 JUnit：本机没有依赖下载通道，标准库够用。
 *
 * Plan / Vocab 只 import java.util，所以 classpath 只需要它们的源码。
 */

import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const ROOT = path.join(HERE, '..')
const JDK = 'F:\\Program Files\\Java\\jdk-21.0.12'
const JAVAC = path.join(JDK, 'bin', 'javac.exe')
const JAVA = path.join(JDK, 'bin', 'java.exe')

const SRC = path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'brain')
const TEST = path.join(ROOT, 'mc-mod', 'test')
const OUT = fs.mkdtempSync(path.join(os.tmpdir(), 'brain-test-'))

const sources = [
  path.join(SRC, 'Vocab.java'),
  path.join(SRC, 'Plan.java'),
  path.join(SRC, 'Goals.java'),
  path.join(SRC, 'Feature.java'),
  path.join(SRC, 'Action.java'),
  path.join(SRC, 'Reflex.java'),
  path.join(SRC, 'Motive.java'),
  path.join(SRC, 'Look.java'),
  path.join(SRC, 'Social.java'),
  path.join(SRC, 'LLMProtocol.java'),
  path.join(SRC, 'Schedule.java'),
  path.join(SRC, 'Exploration.java'),
  path.join(SRC, 'NightSafety.java'),
  path.join(SRC, 'LLMProviders.java'),
  path.join(SRC, 'Decide.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'bridge', 'CraftChooser.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'mlp', 'Json.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'mlp', 'MlpPolicy.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'mlp', 'RawInputPolicy.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'body', 'BodyContract.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'body', 'BodyAdapter.java'),
  path.join(ROOT, 'mc-mod', 'src', 'com', 'dshmc', 'swarm', 'SwarmMetrics.java'),
  path.join(TEST, 'NightSafetyTest.java'),
  path.join(TEST, 'CraftChooserTest.java'),
  path.join(TEST, 'BodyContractTest.java'),
  path.join(TEST, 'MlpPolicyTest.java'),
  path.join(TEST, 'RawInputPolicyTest.java'),
  path.join(TEST, 'SwarmMetricsTest.java'),
  path.join(TEST, 'PlanTest.java'),
  path.join(TEST, 'GoalsTest.java'),
  path.join(TEST, 'DecideTest.java'),
  path.join(TEST, 'MotiveTest.java'),
  path.join(TEST, 'LookTest.java'),
  path.join(TEST, 'SocialTest.java'),
  path.join(TEST, 'LLMProtocolTest.java'),
  path.join(TEST, 'ScheduleTest.java'),
  path.join(TEST, 'ExplorationTest.java'),
  path.join(TEST, 'LLMProvidersTest.java'),
].filter((f) => fs.existsSync(f))

if (!sources.length) {
  console.error('❌ 找不到测试源码')
  process.exit(1)
}

const c = spawnSync(JAVAC, ['-encoding', 'UTF-8', '-nowarn', '-d', OUT, ...sources], { encoding: 'utf8' })
if (c.status !== 0) {
  console.error('❌ 编译失败\n' + (c.stdout || '') + (c.stderr || ''))
  process.exit(1)
}

let code = 0
for (const main of ['PlanTest', 'GoalsTest', 'DecideTest', 'MotiveTest', 'LookTest', 'SocialTest', 'LLMProtocolTest', 'LLMProvidersTest', 'ScheduleTest', 'ExplorationTest', 'NightSafetyTest', 'com.dshmc.bridge.CraftChooserTest', 'BodyContractTest', 'MlpPolicyTest', 'RawInputPolicyTest', 'SwarmMetricsTest']) {
  const r = spawnSync(JAVA, ['-cp', OUT, main], { encoding: 'utf8' })
  process.stdout.write(r.stdout || '')
  if (r.stderr) process.stderr.write(r.stderr)
  if (r.status) code = r.status
}
fs.rmSync(OUT, { recursive: true, force: true })
process.exit(code)
