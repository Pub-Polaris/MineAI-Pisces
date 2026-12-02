/**
 * Body Contract v0（M6.0）
 *
 * 目的：让"决策脑"与"游戏身体"解耦。身体只负责观察/执行/回执，脑只负责决策。
 * 这是最小可用版本，后续 dshmc 服务端假玩家、Mineflayer、真客户端桥都实现同一份观察/动作。
 */

export const CONTRACT_VERSION = 0

export const ACTION_CAPABILITY = {
  move_to: 'move',
  follow_entity: 'move',
  look_at: 'look',
  attack_entity: 'attack',
  break_block: 'break',
  place_block: 'place',
  use_item: 'use',
  use_item_on_block: 'use',
  container: 'container',
  craft: 'craft',
  say: 'chat',
  task: 'task',
  wait: 'wait',
  stop: 'move',
  eat: 'eat',
  flee: 'move',
  jump: 'move',
  hunt: 'attack',
  gather: 'break',
  sleep: 'use',
}

export const DEFAULT_CAPABILITIES = [
  'move', 'look', 'attack', 'break', 'place', 'use', 'container', 'craft', 'chat', 'wait',
  'eat', 'sleep',
]

export function bodyHello({ body, name, capabilities = DEFAULT_CAPABILITIES }) {
  return {
    event: 'hello',
    protocol_version: CONTRACT_VERSION,
    body,
    self: { name },
    capabilities,
    timestamp: Date.now(),
  }
}

/** 观察的最小形状（多余字段允许，缺失必填字段报错） */
export function validateObservation(o) {
  const errors = []
  if (!o || typeof o !== 'object') return ['observation 不是对象']
  if (!o.body) errors.push('缺少 body')
  if (!o.self || typeof o.self !== 'object') {
    errors.push('缺少 self')
  } else {
    for (const k of ['name', 'hp', 'food']) {
      if (o.self[k] === undefined) errors.push(`self.${k} 缺失`)
    }
    if (!Array.isArray(o.self.pos) || o.self.pos.length !== 3) {
      errors.push('self.pos 必须是 [x,y,z]')
    }
  }
  if (!o.world || typeof o.world !== 'object') errors.push('缺少 world')
  if (!o.inventory || typeof o.inventory !== 'object') errors.push('缺少 inventory')
  if (!Array.isArray(o.entities)) errors.push('entities 必须是数组')
  if (!Array.isArray(o.chat)) errors.push('chat 必须是数组')
  if (!Array.isArray(o.capabilities)) errors.push('capabilities 必须是数组')
  return errors
}

/** 动作请求（脑 → 身体） */
export function makeAction(action, params = {}, requestId = null) {
  if (!ACTION_CAPABILITY[action]) throw new Error('未知动作：' + action)
  return {
    event: 'action_request',
    protocol_version: CONTRACT_VERSION,
    request_id: requestId || `req-${Date.now()}-${Math.floor(Math.random() * 1e6)}`,
    action,
    params,
    timestamp: Date.now(),
  }
}

export function validateAction(a) {
  const errors = []
  if (!a || typeof a !== 'object') return ['action 不是对象']
  if (!a.action) errors.push('缺少 action')
  else if (!ACTION_CAPABILITY[a.action]) errors.push('未知 action: ' + a.action)
  if (!a.params || typeof a.params !== 'object') errors.push('缺少 params')
  if (a.action === 'move_to') {
    for (const k of ['x', 'y', 'z']) {
      if (typeof a.params[k] !== 'number') errors.push(`move_to.params.${k} 必须是数字`)
    }
  }
  if (a.action === 'say' && typeof a.params.text !== 'string') {
    errors.push('say.params.text 必须是字符串')
  }
  return errors
}

/** 动作回执（身体 → 脑） */
export function makeResult(requestId, { ok, effect = 'failed', error = null, evidence = null }) {
  return {
    event: 'action_result',
    protocol_version: CONTRACT_VERSION,
    request_id: requestId,
    ok: Boolean(ok),
    effect,
    error,
    evidence,
    timestamp: Date.now(),
  }
}

export function supports(capabilities, action) {
  return (capabilities || []).includes(ACTION_CAPABILITY[action])
}
