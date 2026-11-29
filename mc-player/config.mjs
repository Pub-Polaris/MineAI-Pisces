/**
 * config.mjs — 插件配置的默认值（从 index.js 抽出来）。
 *
 * 单一来源：`tools/check-linkage.mjs` 会读这里和 `cordis.patch.yml` 比对键集，
 * 两边不一致就报错（以前靠人工核对）。
 */

export const DEFAULT_CFG = {
  defaultHost: '127.0.0.1',
  defaultPort: 25565,
  defaultUsername: 'DSHAgent',
  defaultVersion: '1.21.1',
  actionTimeoutMs: 120000,
  viewRadius: 16,
  avoidBlocks: ['lava', 'flowing_lava', 'fire', 'bedrock'],
  stagnationMs: 6000,
  stagnationDistance: 1.5,
  // 看门狗：游戏里发生这些事就把 AI 叫醒
  wakeOnChat: true,
  wakeOnDamage: true,
  wakeOnDeath: true,
  heartbeatSec: 60,
  maxWakePerMinute: 12,
  observeMs: 1500,
  // 拟人化：平滑转头 + 随机节奏。关掉它会变成瞬间转头连挖（像机器人）
  humanize: true,
  // 决策机（L1 层）：本地 10Hz，零 token。关掉就退回"只有工具、没有自主"
  // 🔴 默认 false：机器人不会自己行动，必须 DSH 调 mc_brain on。
  //    以前默认 true 且无条件 start()，进游戏就自己接管键盘，人完全没有控制权。
  brainEnabled: false,
  brainHz: 10,
  // 决策引擎：'layered' = 反射 + 效用目标（新），'rules' = 旧的 9 条优先级规则（A/B 对比用）
  decisionEngine: 'layered',
  escalateDedupMs: 60000,
  escalateRepeatMs: 300000,
  // 客户端桥只认这个玩家；别人的客户端上报会被忽略，命令也不会发给他们
  clientUsername: 'Sakura',
  clientBridgePort: 18765,
  // 失败路径：连续失败要退避，退到头交棒给 LLM，绝不 10Hz 空转
  failBackoffAfter: 3,
  failBackoffMs: 20000,
  failBackoffMaxMs: 120000,
  failEscalateAfter: 6,
  maxEscalatePerMinute: 12,
}