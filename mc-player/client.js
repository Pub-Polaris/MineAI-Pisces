/**
 * dsh-plugin-mc-player — 面板半边（Web 客户端）。
 *
 * 放在对话输入框下方的 dock 槽里：平时是一条窄状态条（血量/饥饿/坐标/按钮），
 * 点名字展开成卡片，多出俯视地图、背包、最近事件。
 *
 * 数据来自宿主同源接口 /mc/api/*，不经过模型，所以刷新很便宜。
 */

window.__ModuleLoader__.load({
  id: 'dsh-plugin-mc-player',
  factory(require) {
    const React = require('react')
    const h = React.createElement

    const API = '/mcplayer/api'
    const POLL_MS = 2000

    async function api(path, init) {
      try {
        const r = await fetch(API + path, init)
        if (!r.ok) return { ok: false, error: 'HTTP ' + r.status }
        return await r.json()
      } catch (e) {
        return { ok: false, error: String((e && e.message) || e) }
      }
    }

    const postJson = (path, body) =>
      api(path, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body || {}),
      })

    /* ---------------- 样式 ---------------- */

    const S = {
      input: {
        flex: '1 1 auto', minWidth: 0,
        padding: '2px 5px', fontSize: 11,
        borderRadius: 4, border: '1px solid rgba(128,128,128,.45)',
        background: 'transparent', color: 'inherit',
      },
      accRow: { display: 'flex', alignItems: 'center', gap: 6, fontSize: 11, padding: '1px 0' },
      accType: { fontSize: 10, opacity: 0.75, padding: '0 4px', borderRadius: 3, border: '1px solid rgba(128,128,128,.45)' },
      btnSm: { fontSize: 11, padding: '1px 6px', borderRadius: 4, cursor: 'pointer' },

      wrap: {
        display: 'flex',
        alignItems: 'center',
        flexWrap: 'wrap',
        gap: 8,
        padding: '4px 8px',
        fontSize: 12,
        lineHeight: 1.4,
        borderRadius: 8,
        border: '1px solid rgba(128,128,128,0.35)',
        background: 'rgba(128,128,128,0.08)',
        color: 'inherit',
      },
      dot: (on) => ({
        width: 8,
        height: 8,
        borderRadius: 4,
        background: on ? '#3fbf5f' : '#999',
        flex: '0 0 auto',
      }),
      name: { cursor: 'pointer', fontWeight: 600 },
      dim: { opacity: 0.65 },
      btn: {
        fontSize: 11,
        padding: '2px 8px',
        borderRadius: 6,
        border: '1px solid rgba(128,128,128,0.45)',
        background: 'transparent',
        color: 'inherit',
        cursor: 'pointer',
      },
      card: {
        marginTop: 6,
        padding: 10,
        borderRadius: 8,
        border: '1px solid rgba(128,128,128,0.35)',
        background: 'rgba(128,128,128,0.06)',
      },
      map: {
        fontFamily: 'ui-monospace, Consolas, monospace',
        fontSize: 9,
        lineHeight: '9px',
        letterSpacing: 0,
        whiteSpace: 'pre',
        overflowX: 'auto',
        margin: '6px 0',
      },
      chip: {
        display: 'inline-block',
        padding: '1px 6px',
        margin: '2px 4px 2px 0',
        borderRadius: 999,
        border: '1px solid rgba(128,128,128,0.35)',
        fontSize: 11,
      },
      err: { color: '#d9534f', fontSize: 11 },
    }

    function bar(v, max, color) {
      const pct = Math.max(0, Math.min(100, (v / max) * 100))
      return h('span', {
        style: {
          display: 'inline-block',
          width: 44,
          height: 6,
          borderRadius: 3,
          background: 'rgba(128,128,128,0.3)',
          overflow: 'hidden',
          verticalAlign: 'middle',
        },
      }, h('span', { style: { display: 'block', width: pct + '%', height: '100%', background: color } }))
    }

    /* ---------------- 组件 ---------------- */

    /**
     * 账户设置区。
     *
     * 为什么放在面板里而不是单独的模态框：面板已经挂在输入框下方、已经通了
     * /mcplayer/api，再加一个槽位和一套模态框只是重复造轮子。
     * 这里做的事和 whale-craft 的「MC 设置 → 账户」一样：
     * 看有哪些账户、加离线账户、加皮肤站账户、删账户。
     *
     * 密码只在这一个请求里过一手，宿主那边也不落盘（宿主只存 accessToken）。
     */
    function Accounts() {
      const [list, setList] = React.useState(null)
      const [servers, setServers] = React.useState([])
      const [mode, setMode] = React.useState('offline')
      const [f, setF] = React.useState({ name: '', server: 'https://littleskin.cn/api/yggdrasil', username: '', password: '' })
      const [msg, setMsg] = React.useState('')
      const [busy, setBusy] = React.useState(false)

      const load = async () => {
        const r = await api('/accounts')
        if (r && r.ok) {
          setList(r.accounts || [])
          setServers(r.servers || [])
        } else setList([])
      }
      React.useEffect(() => { load() }, [])

      const set = (k) => (e) => setF({ ...f, [k]: e.target.value })

      const submit = async () => {
        setBusy(true)
        setMsg('')
        const r = mode === 'offline'
          ? await postJson('/accounts/offline', { name: f.name })
          : await postJson('/accounts/yggdrasil', { server: f.server, username: f.username, password: f.password })
        setBusy(false)
        if (!r || r.ok === false) { setMsg((r && r.error) || '失败'); return }
        setMsg('已添加 ' + (r.account && r.account.name))
        setF({ ...f, name: '', username: '', password: '' })
        load()
      }

      const del = async (id) => {
        await postJson('/accounts/remove/' + encodeURIComponent(id), {})
        load()
      }

      const input = (k, ph, type) => h('input', {
        style: S.input,
        placeholder: ph,
        type: type || 'text',
        value: f[k],
        onChange: set(k),
      })

      const rows = (list || []).map((a) => h('div', { key: a.id, style: S.accRow },
        h('span', { style: S.accType }, a.type === 'offline' ? '离线' : a.type === 'yggdrasil' ? '皮肤站' : '正版'),
        h('span', { style: { flex: '1 1 auto' } }, a.name + (a.serverName ? ` @ ${a.serverName}` : '')),
        h('span', { style: S.dim, title: a.uuid }, (a.uuid || '').slice(0, 8)),
        h('button', { style: S.btnSm, onClick: () => del(a.id) }, '删除')))

      return h('div', { style: { marginTop: 8, borderTop: '1px solid rgba(128,128,128,.3)', paddingTop: 6 } },
        h('div', { style: { fontSize: 11, opacity: 0.8, marginBottom: 4 } }, '账户'),
        list === null ? h('div', { style: S.dim }, '加载中…')
          : list.length ? rows : h('div', { style: S.dim }, '还没有账户'),
        h('div', { style: { display: 'flex', gap: 4, marginTop: 6 } },
          h('button', { style: { ...S.btnSm, opacity: mode === 'offline' ? 1 : 0.55 }, onClick: () => setMode('offline') }, '离线'),
          h('button', { style: { ...S.btnSm, opacity: mode === 'yggdrasil' ? 1 : 0.55 }, onClick: () => setMode('yggdrasil') }, '皮肤站'),
          h('button', { style: { ...S.btnSm, opacity: mode === 'microsoft' ? 1 : 0.55 }, onClick: () => { setMode('microsoft'); setMsg('正版登录还没接（要 prismarine-auth）') } }, '正版')),
        mode === 'offline'
          ? h('div', { style: { display: 'flex', gap: 4, marginTop: 4 } }, input('name', '用户名 3-16 位'), h('button', { style: S.btnSm, onClick: submit, disabled: busy }, busy ? '…' : '添加'))
          : mode === 'yggdrasil'
            ? h('div', { style: { display: 'flex', flexDirection: 'column', gap: 4, marginTop: 4 } },
                input('server', '皮肤站地址（可只填域名）'),
                input('username', '皮肤站账号'),
                input('password', '密码（不落盘）', 'password'),
                h('button', { style: S.btnSm, onClick: submit, disabled: busy }, busy ? '登录中…' : '登录并添加'))
            : null,
        msg ? h('div', { style: S.err }, msg) : null,
        servers.length ? h('div', { style: { ...S.dim, marginTop: 4, fontSize: 10 } }, '已知皮肤站：' + servers.map((s) => s.name).join('、')) : null,
      )
    }

    function Panel() {
      const [open, setOpen] = React.useState(false)
      const [data, setData] = React.useState(null)
      const [view, setView] = React.useState(null)
      const [busy, setBusy] = React.useState('')
      const [msg, setMsg] = React.useState('')

      // 状态轮询：便宜，2 秒一次
      React.useEffect(() => {
        let alive = true
        let timer = null
        const tick = async () => {
          const d = await api('/status')
          if (!alive) return
          setData(d)
          timer = setTimeout(tick, POLL_MS)
        }
        tick()
        return () => {
          alive = false
          if (timer) clearTimeout(timer)
        }
      }, [])

      // 地图只在展开时拉，避免无谓开销
      React.useEffect(() => {
        if (!open) return undefined
        let alive = true
        const load = async () => {
          const v = await api('/view?r=20')
          if (alive) setView(v)
        }
        load()
        const t = setInterval(load, 4000)
        return () => {
          alive = false
          clearInterval(t)
        }
      }, [open])

      const bot = data && data.bot ? data.bot : { connected: false }
      const on = Boolean(bot.connected)

      const run = async (label, path, body) => {
        setBusy(label)
        setMsg('')
        const r = await postJson(path, body)
        setBusy('')
        if (!r || r.ok === false) setMsg((r && r.error) || '失败')
        else setMsg(label + ' ✓')
        const d = await api('/status')
        setData(d)
      }

      const btn = (label, fn, disabled) =>
        h('button', {
          style: { ...S.btn, opacity: disabled || busy ? 0.5 : 1 },
          disabled: disabled || Boolean(busy),
          onClick: fn,
        }, busy === label ? '…' : label)

      const head = h('div', { style: S.wrap },
        h('span', { style: S.dot(on) }),
        h('span', { style: S.name, onClick: () => setOpen(!open), title: '点我展开/收起' },
          (bot.username || 'DSHAgent') + (open ? ' ▾' : ' ▸')),
        on
          ? h(React.Fragment, null,
              h('span', { title: '血量' }, '❤ ', bar(bot.health ?? 0, 20, '#d9534f'), ' ', String(bot.health ?? '?')),
              h('span', { title: '饥饿' }, '🍗 ', bar(bot.food ?? 0, 20, '#c9a227'), ' ', String(bot.food ?? '?')),
              bot.position ? h('span', { style: S.dim },
                `x${bot.position.x} y${bot.position.y} z${bot.position.z}`) : null,
            )
          : h('span', { style: S.dim }, '未连接'),
        h('span', { style: { flex: '1 1 auto' } }),
        on
          ? btn('砍树', () => run('砍树', '/action', { action: 'gather_wood', count: 8, radius: 32 }))
          : btn('连接', () => run('连接', '/connect', {})),
        on ? btn('挖矿', () => run('挖矿', '/action', { action: 'mine', count: 8, radius: 16 })) : null,
        on ? btn('捡', () => run('捡', '/action', { action: 'pickup', radius: 12 })) : null,
        on ? btn('停', () => run('停', '/action', { action: 'stop' })) : null,
        on ? btn('断开', () => run('断开', '/disconnect', {})) : null,
        msg ? h('span', { style: S.err }, msg) : null,
      )

      if (!open) return head

      const inv = bot.inventory && bot.inventory.length
        ? bot.inventory.map((i) => h('span', { key: i.name, style: S.chip }, `${i.name} ×${i.count}`))
        : h('span', { style: S.dim }, '背包是空的')

      const ev = (data && data.events ? data.events : []).slice(-8).map((e, i) =>
        h('div', { key: i, style: { fontSize: 11, opacity: 0.75 } },
          `· ${e.kind}: ${String(e.text).slice(0, 120)}`))

      const map = view && view.ok && view.rows
        ? h('pre', { style: S.map }, view.rows.join('\n'))
        : h('div', { style: S.dim }, view && view.error ? view.error : '加载地图…')

      return h('div', null,
        head,
        h('div', { style: S.card },
          bot.position
            ? h('div', { style: { fontSize: 11, marginBottom: 4 } },
                `坐标 ${bot.position.x}, ${bot.position.y}, ${bot.position.z}　` +
                `维度 ${bot.dimension || '?'}　玩家 ${(bot.players || []).join(', ')}`)
            : null,
          h('div', { style: { marginBottom: 4 } }, inv),
          map,
          view && view.legend ? h('div', { style: { fontSize: 10, opacity: 0.6 } }, view.legend) : null,
          ev.length ? h('div', { style: { marginTop: 6 } }, ev) : null,
          h(Accounts, null),
        ),
      )
    }

    return {
      inject: ['slots'],
      apply(ctx) {
        ctx.slots.inject('conversation.composer.dock', () =>
          ctx.slots.register(
            { name: 'conversation.composer.dock', id: 'mc-player-panel', order: 40 },
            Panel,
          ))
      },
    }
  },
})
