import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { AccountStore, offlineUuid, normalizeServerUrl, KNOWN_AUTH_SERVERS } from '../mc-player/accounts.mjs'

let pass = 0, fail = 0
const t = (n, c, d = '') => { if (c) pass++; else { fail++; console.log(`    FAIL ${n}  ${d}`) } }
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'acc-'))

// 离线 UUID 必须是 v3 且稳定
const u1 = offlineUuid('Steve')
t('离线 uuid 是 v3 格式', /^[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(u1), u1)
t('离线 uuid 稳定', offlineUuid('Steve') === u1)
t('不同名字不同 uuid', offlineUuid('Alex') !== u1)

// 地址规范化
t('只填域名补成 api/yggdrasil', normalizeServerUrl('littleskin.cn') === 'https://littleskin.cn/api/yggdrasil')
t('带末尾斜杠去掉', normalizeServerUrl('https://a.com/yggdrasil/') === 'https://a.com/yggdrasil')
t('卡片格式能解', normalizeServerUrl('authlib-injector:yggdrasil-server:https%3A%2F%2Fx.com%2Fygg') === 'https://x.com/ygg')
t('内置皮肤站里有 LittleSkin', KNOWN_AUTH_SERVERS.some((s) => s.url.includes('littleskin')))

// 离线账户
const st = new AccountStore(dir)
const a = st.addOffline('Steve')
t('加离线账户成功', a.name === 'Steve' && a.type === 'offline')
t('对外视图不含密钥', !('password' in a) && !('accessToken' in a))
t('非法用户名被拒', (() => { try { st.addOffline('a') ; return false } catch { return true } })())
t('重复加不报错但会多一条', (() => { st.addOffline('Steve'); return st.list().filter((x) => x.name === 'Steve').length === 2 })())
t('删除能删掉', st.remove(a.id) === true)
t('删除后查不到', st.get(a.id) === null)

// 启动凭证
const b = st.addOffline('Alex')
const cred = await st.resolveForLaunch(b.id)
t('离线启动凭证有 username/uuid', Boolean(cred.username && cred.uuid))
t('离线 accessToken 是 0', cred.accessToken === '0')

// 持久化
const st2 = new AccountStore(dir)
t('重开后账户还在', st2.list().some((x) => x.name === 'Alex'))
t('重开后凭证文件独立存在', fs.existsSync(path.join(dir, 'cred.json')))

console.log(`\n  accounts: ${pass} passed / ${fail} failed`)
if (fail > 0) process.exit(1)