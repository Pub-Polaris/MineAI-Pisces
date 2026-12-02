import assert from 'node:assert'
import {
  CONTRACT_VERSION, validateObservation, makeAction, validateAction, makeResult, bodyHello, supports,
} from '../contract/body-contract.mjs'

const observation = {
  body: 'mineflayer',
  self: { name: 'Sakura', hp: 20, food: 17, pos: [0, 70, 0] },
  world: { dayTime: 6000, isNight: false, dimension: 'minecraft:overworld' },
  inventory: { oak_log: 3 },
  entities: [],
  chat: [],
  capabilities: ['move', 'chat'],
}

assert.equal(CONTRACT_VERSION, 0)
assert.deepEqual(validateObservation(observation), [])

const bad = structuredClone(observation)
delete bad.self.hp
assert.ok(validateObservation(bad).some((e) => e.includes('self.hp')))

const a = makeAction('move_to', { x: 1, y: 2, z: 3 })
assert.equal(a.event, 'action_request')
assert.deepEqual(validateAction(a), [])
assert.ok(validateAction(makeAction('say', { text: 'hi' })).length === 0)
assert.throws(() => makeAction('fly'), /未知动作/)
assert.ok(supports(observation.capabilities, 'move_to'))
assert.ok(!supports(observation.capabilities, 'break_block'))

const r = makeResult(a.request_id, { ok: true, effect: 'observed' })
assert.equal(r.request_id, a.request_id)
assert.equal(r.ok, true)
assert.equal(r.effect, 'observed')

const hello = bodyHello({ body: 'mineflayer', name: 'Sakura' })
assert.equal(hello.event, 'hello')
assert.equal(hello.protocol_version, CONTRACT_VERSION)

console.log('contract.test: PASS (Body Contract v0 形状/校验/回执)')
