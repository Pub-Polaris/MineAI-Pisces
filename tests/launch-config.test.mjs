import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { loadLaunchConfig, saveLaunchConfig, missingFields, DEFAULT_LAUNCH } from '../mc-player/launch-config.mjs'

let pass = 0, fail = 0
const t = (n, c, d = '') => { if (c) pass++; else { fail++; console.log(`    FAIL ${n}  ${d}`) } }

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lc-'))
t('空目录返回默认值', loadLaunchConfig(dir).username === DEFAULT_LAUNCH.username)

const saved = saveLaunchConfig(dir, { username: 'Steve', world: '新的世界', batPath: 'C:/x.bat', memoryMb: '8192' })
t('保存后能读回', loadLaunchConfig(dir).username === 'Steve')
t('数字字段被转成数字', typeof loadLaunchConfig(dir).memoryMb === 'number' && loadLaunchConfig(dir).memoryMb === 8192)
t('未知键被忽略', (() => { saveLaunchConfig(dir, { hacker: 'x' }); return loadLaunchConfig(dir).hacker === undefined })())
t('缺 username 会报', missingFields({ ...DEFAULT_LAUNCH }).includes('username'))
t('bat 不存在会报', missingFields({ username: 'a', batPath: 'C:/nope-xyz.bat' }).some((m) => m.includes('不存在')))
t('齐全时无缺项', missingFields({ username: 'a', batPath: 'E:/工程文件/MC_DSH/tests/launch-config.test.mjs' }).length === 0)

fs.writeFileSync(path.join(dir, 'launch.json'), '{ 坏 json', 'utf8')
t('坏文件退回默认值不抛', loadLaunchConfig(dir).username === DEFAULT_LAUNCH.username)

console.log(`\n  launch-config: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)