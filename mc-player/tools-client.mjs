/**
 * tools-client.mjs — `mc_client` 工具（直通 mod 的原始动作）。
 *
 * 从 index.js 抽出来的第一个 tool（原来 2324 行）。
 * 依赖用工厂注入，避免这个模块反过来 import index.js 造成环。
 */

export function createClientTool({ defineTool, textOut, clientBridge }) {
  return defineTool({
      name: 'mc_client',
      description:
        '通过真实 NeoForge 客户端里的 dshmc mod 读写（L0 的第二后端，能看 mod 内容与自定义 GUI）。\n' +
        '· state — 读客户端看到的世界：位置/视角/血量/背包/附近方块/实体/打开的容器 GUI\n' +
        '· say — 让客户端在游戏里说话\n' +
        '· look — 设置视角 yaw/pitch\n' +
        '· ping — 测连通',
      parameters: {
        action: {
          type: 'string',
          description: 'state / say / look / walk / jump / dig / digNearest / blockAt / attack / use / stop / ping / containerOpen / containerList / containerClick / containerClose',
          required: true,
        },
        text: { type: 'string', description: 'say 时要说的内容' },
        yaw: { type: 'number', description: 'look 的 yaw（度）' },
        pitch: { type: 'number', description: 'look 的 pitch（度）' },
        x: { type: 'number', description: 'walk/dig/use 的目标 X' },
        y: { type: 'number', description: 'dig/use 的目标 Y' },
        z: { type: 'number', description: 'walk/dig/use 的目标 Z' },
        ms: { type: 'number', description: 'walk/dig 的超时毫秒' },
        block: { type: 'string', description: 'digNearest 要找的方块名（log / stone / iron_ore）' },
        item: { type: 'string', description: 'craft 要合成的物品 id（如 crafting_table / stick / wooden_pickaxe）' },
        count: { type: 'number', description: 'craft 的次数' },
        radius: { type: 'number', description: 'digNearest / attack 的搜索半径' },
        player: { type: 'string', description: 'lookAtPlayer 的目标玩家名' },
      },
      output: textOut(),
      async execute(args) {
        const action = String(args.action || 'state').trim()
        if (action === 'state') {
          return JSON.stringify(clientBridge.snapshot(), null, 2)
        }
        const params = {}
        for (const k of ['text', 'block', 'player', 'item']) {
          if (args[k] !== undefined) params[k] = String(args[k])
        }
        for (const k of ['yaw', 'pitch', 'x', 'y', 'z', 'ms', 'radius', 'count', 'slot', 'button', 'mode']) {
          if (args[k] !== undefined) params[k] = Number(args[k])
        }
        try {
          const r = await clientBridge.call(action, params, 6000)
          return JSON.stringify(r, null, 2)
        } catch (e) {
          return JSON.stringify(
            { ok: false, error: (e && e.message) || String(e), connected: clientBridge.connected },
            null,
            2,
          )
        }
      },
  })
}
