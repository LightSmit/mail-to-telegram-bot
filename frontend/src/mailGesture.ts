type Handlers = {
  menu: () => void
  blockClick: () => void
  onFinish?: () => void
  left?: () => void
  right?: () => void
}

// Keep the original implicit capture on the touched element. A change of
// target (e.g. from a nested span to its button) must not end the gesture.
export function trackMailPress(button: HTMLButtonElement, down: PointerEvent, handlers: Handlers) {
  const item = handlers.left || handlers.right ? button.closest<HTMLElement>('.mail-item') : null
  const width = item?.clientWidth || 320
  const threshold = Math.max(48, Math.min(64, Math.round(width * 0.16)))
  let axis: 'pending' | 'horizontal' | 'vertical' = 'pending'
  let done = false
  let moved = false
  const timer = window.setTimeout(() => {
    if (done || moved) return
    if (button.disabled || !button.isConnected) return cancel()
    cancel()
    handlers.menu()
  }, 500)

  function cleanup() {
    done = true
    window.clearTimeout(timer)
    window.removeEventListener('pointermove', move, true)
    window.removeEventListener('pointerup', up, true)
    window.removeEventListener('pointercancel', interrupt, true)
    window.removeEventListener('pointerdown', another, true)
    window.removeEventListener('blur', cancel)
    window.removeEventListener('pagehide', cancel)
    document.removeEventListener('visibilitychange', cancel)
    if (item && axis === 'horizontal') {
      delete item.dataset.dragging
      delete item.dataset.armed
      delete item.dataset.wide
      item.style.removeProperty('--mail-shift')
    }
    handlers.onFinish?.()
  }

  function cancel() {
    if (done) return
    handlers.blockClick()
    cleanup()
  }

  function another(event: PointerEvent) {
    if (event.pointerId !== down.pointerId) cancel()
  }

  function interrupt(event: PointerEvent) {
    if (event.pointerId === down.pointerId) cancel()
  }

  function sample(event: PointerEvent) {
    const dx = event.clientX - down.clientX
    const x = Math.abs(dx)
    const y = Math.abs(event.clientY - down.clientY)
    if (!moved && Math.max(x, y) >= 8) {
      moved = true
      window.clearTimeout(timer)
      handlers.blockClick()
    }
    if (moved && axis === 'pending') {
      if (!item || y >= x) axis = 'vertical'
      else if (x >= y * 1.2) axis = 'horizontal'
    }
    if (axis !== 'horizontal') return null
    return (dx > 0 ? handlers.right : handlers.left) ? dx : 0
  }

  function move(event: PointerEvent) {
    if (event.pointerId !== down.pointerId || done) return
    if (!button.isConnected || button.disabled) return cancel()
    const dx = sample(event)
    if (!item || dx === null) return
    // Move the whole row from a single coordinate, without rendering React
    // on every pointer event. Only animate the return after release.
    if (item.dataset.dragging === undefined) item.dataset.dragging = ''
    item.toggleAttribute('data-armed', Math.abs(dx) >= threshold)
    item.toggleAttribute('data-wide', Math.abs(dx) >= 176)
    item.style.setProperty('--mail-shift', Math.max(-width, Math.min(width, dx)) + 'px')
  }

  function up(event: PointerEvent) {
    if (event.pointerId !== down.pointerId || done) return
    if (!button.isConnected || button.disabled) return cancel()
    // A quick flick may end beyond the last move. Returning under the
    // threshold before lifting the finger deliberately cancels the action.
    const dx = sample(event)
    cleanup()
    if (dx !== null && Math.abs(dx) >= threshold) {
      const action = dx > 0 ? handlers.right : handlers.left
      action?.()
    }
  }

  // Only install listeners for the duration of this press. Let the WebView
  // handle vertical scrolling and pinch zoom without preventDefault().
  window.addEventListener('pointermove', move, { capture: true, passive: true })
  window.addEventListener('pointerup', up, true)
  window.addEventListener('pointercancel', interrupt, true)
  window.addEventListener('pointerdown', another, true)
  window.addEventListener('blur', cancel)
  window.addEventListener('pagehide', cancel)
  document.addEventListener('visibilitychange', cancel)
  return cancel
}
