import test from 'node:test'
import assert from 'node:assert/strict'
import { trackMailPress } from '../src/mailGesture.ts'

function press(t, { left = true, right = true, width = 360 } = {}) {
  const calls = []
  let hold
  const win = new EventTarget()
  win.setTimeout = fn => { hold = fn; return 1 }
  win.clearTimeout = () => { hold = undefined }
  globalThis.window = win
  globalThis.document = new EventTarget()
  const item = {
    clientWidth: width,
    dataset: {},
    toggleAttribute(name, on) {
      if (on) this.dataset[name.slice(5)] = ''
      else delete this.dataset[name.slice(5)]
    },
    style: new Map(),
  }
  item.style.setProperty = item.style.set
  item.style.removeProperty = item.style.delete
  const button = { isConnected: true, disabled: false, closest: () => item }
  let blocked = false
  const cancel = trackMailPress(button, { clientX: 180, clientY: 100, pointerId: 7 }, {
    left: left ? () => calls.push('left') : undefined,
    right: right ? () => calls.push('right') : undefined,
    menu: () => calls.push('menu'),
    blockClick: () => { blocked = true },
  })
  t.after(() => {
    cancel()
    delete globalThis.window
    delete globalThis.document
  })
  function fire(type, dx = 0, dy = 0, pointerId = 7) {
    const target = type === 'visibilitychange' ? document : win
    target.dispatchEvent(Object.assign(new Event(type), { clientX: 180 + dx, clientY: 100 + dy, pointerId }))
  }
  return {
    fire, calls, button, cancel, hold: () => hold?.(), blocked: () => blocked,
    shift: () => item.style.get('--mail-shift'), armed: () => 'armed' in item.dataset,
  }
}

test('nested target capture loss and pointerleave do not snap the message back', t => {
  const p = press(t)
  for (const x of [13, 26, 42, 63, 81, 117, 152]) {
    p.fire('pointermove', x, 3)
    p.fire('lostpointercapture')
    p.fire('pointerleave')
    assert.equal(p.shift(), x + 'px')
    assert.equal(p.armed(), x >= 58)
  }
  assert.deepEqual(p.calls, [])
  p.fire('pointerup', 152)
  p.fire('pointerup', 152)
  assert.deepEqual(p.calls, ['right'])
  assert.equal(p.shift(), undefined)
  assert.ok(p.blocked())
})

test('left swipe survives a hold, vertical drift and unrelated release', t => {
  const p = press(t)
  p.fire('pointermove', -24)
  p.hold()
  p.fire('pointerup', -130, 4, 8)
  p.fire('pointercancel', 0, 0, 8)
  p.fire('pointermove', -98, 120)
  assert.equal(p.shift(), '-98px')
  p.fire('pointerup', -98, 120)
  assert.deepEqual(p.calls, ['left'])
})

test('releasing under threshold after crossing it cancels without a click', t => {
  const p = press(t)
  p.fire('pointermove', 100)
  p.fire('pointermove', 29)
  assert.equal(p.armed(), false)
  p.fire('pointerup', 16)
  assert.ok(p.blocked())
  assert.deepEqual(p.calls, [])
})

test('fast flick uses final pointer coordinates', t => {
  const p = press(t)
  p.fire('pointermove', 28)
  p.fire('pointerup', 70)
  assert.deepEqual(p.calls, ['right'])
})

test('vertical scroll does not turn into a swipe or a hold', t => {
  const p = press(t)
  p.fire('pointermove', 3, 18)
  p.fire('pointermove', 148, 32)
  p.hold()
  p.fire('pointerup', 150, 35)
  assert.equal(p.shift(), undefined)
  assert.ok(p.blocked())
  assert.deepEqual(p.calls, [])
})

test('search and sent mail do not run an unsupported right swipe', t => {
  const p = press(t, { right: false })
  p.fire('pointermove', 128)
  p.fire('pointerup', 128)
  assert.ok(p.blocked())
  assert.deepEqual(p.calls, [])
})

test('small finger drift preserves a tap', t => {
  const p = press(t)
  p.fire('pointermove', 4, 3)
  p.fire('pointerup', 4, 3)
  p.hold()
  assert.equal(p.blocked(), false)
  assert.deepEqual(p.calls, [])
})

test('stationary long press on an attachment opens only its menu', t => {
  const p = press(t, { left: false, right: false })
  p.hold()
  p.fire('pointermove', 120)
  p.fire('pointerup', 120)
  assert.ok(p.blocked())
  assert.deepEqual(p.calls, ['menu'])
})

for (const reason of ['pointercancel', 'blur', 'pagehide', 'visibilitychange', 'second finger', 'unmount']) {
  test(reason + ' clears motion without committing', t => {
    const p = press(t)
    p.fire('pointermove', 82)
    if (reason === 'second finger') p.fire('pointerdown', 0, 0, 8)
    else if (reason === 'unmount') p.cancel()
    else p.fire(reason)
    p.fire('pointerup', 90)
    p.hold()
    assert.equal(p.shift(), undefined)
    assert.equal(p.armed(), false)
    assert.deepEqual(p.calls, [])
  })
}
