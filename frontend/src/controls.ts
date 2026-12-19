import { pulse } from './feedback'

// One listener set for all screens. Native click, scrolling and focus stay untouched.
const controls = 'button, [role="button"], a.primary, a.secondary, a.tinted, a.link-button'
const reduced = window.matchMedia('(prefers-reduced-motion: reduce)')
let press: { el: HTMLElement; id: number; box: DOMRect } | undefined

function release() {
  if (!press) return
  const { el } = press
  press = undefined
  el.removeAttribute('data-contact')
  for (const key of ['--spot-x', '--spot-y', '--pull-x', '--pull-y', '--lift']) el.style.removeProperty(key)
}

function move(e: PointerEvent) {
  if (!press || press.id !== e.pointerId) return
  const { el, box } = press
  const x = e.clientX - box.left
  const y = e.clientY - box.top
  if (!el.isConnected || x < -10 || x > box.width + 10 || y < -10 || y > box.height + 10) {
    release()
    return
  }
  const style = el.style
  style.setProperty('--spot-x', x + 'px')
  style.setProperty('--spot-y', y + 'px')
  style.setProperty('--pull-x', 4 * Math.tanh(2 * x / box.width - 1) + 'px')
  style.setProperty('--pull-y', 2.5 * Math.tanh(2 * y / box.height - 1) + 'px')
}

function down(e: PointerEvent) {
  if (!e.isPrimary || e.button !== 0 || reduced.matches) return
  release()
  const el = e.target instanceof Element ? e.target.closest<HTMLElement>(controls) : null
  if (!el || el.closest('.tabbar, :disabled, [aria-disabled="true"], [inert]')) return
  const box = el.getBoundingClientRect()
  if (!box.width || !box.height) return
  press = { el, id: e.pointerId, box }
  // Cap the growth in pixels so wide actions stay inside the viewport.
  el.style.setProperty('--lift', String(1 + Math.min(.09, 11 / box.width, 7 / box.height)))
  el.setAttribute('data-contact', '')
  move(e)
}

function finish(e: PointerEvent) {
  if (press?.id === e.pointerId) release()
}

const options = { passive: true, capture: true }
window.addEventListener('pointerdown', down, options)
window.addEventListener('pointermove', move, options)
window.addEventListener('pointerup', finish, options)
window.addEventListener('pointercancel', finish, options)
window.addEventListener('blur', release)
window.addEventListener('pagehide', release)
document.addEventListener('scroll', release, options)
document.addEventListener('visibilitychange', release)
if (typeof reduced.addEventListener === 'function') reduced.addEventListener('change', release)

// Only a completed click can trigger feedback, never a cancelled swipe.
document.addEventListener('click', event => {
  if (!event.isTrusted || !event.detail || !(event.target instanceof Element)) return
  const button = event.target.closest('button.primary, button.chip, button.star-button, button.switch')
  if (!button || button.closest(':disabled, [aria-disabled="true"], [inert], .feedback-setting')) return
  pulse('tap')
}, options)
