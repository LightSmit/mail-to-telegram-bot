import { useEffect, useRef, type MouseEvent, type PointerEvent } from 'react'

type Gesture = {
  id: number
  track: HTMLElement
  box: DOMRect
  start: number
  x: number
  y: number
  sliding: boolean
}

function clearPreview(gesture: Gesture | null) {
  if (!gesture) return
  gesture.track.removeAttribute('data-sliding')
  gesture.track.style.removeProperty('--tab-preview')
  gesture.track.style.removeProperty('--tab-stretch')
}

// Move only the indicator during the gesture. Opening a screen may start requests.
export function useTabSlide(count: number, current: number, select: (index: number) => void) {
  const active = useRef<Gesture | null>(null)
  const ignoreUntil = useRef(0)

  useEffect(() => {
    function reset() {
      if (!active.current) return
      clearPreview(active.current)
      active.current = null
      ignoreUntil.current = performance.now() + 600
    }
    window.addEventListener('blur', reset)
    window.addEventListener('pagehide', reset)
    document.addEventListener('visibilitychange', reset)
    return () => {
      reset()
      window.removeEventListener('blur', reset)
      window.removeEventListener('pagehide', reset)
      document.removeEventListener('visibilitychange', reset)
    }
  }, [count, current])

  function onPointerDown(e: PointerEvent<HTMLElement>) {
    if (!e.isPrimary || e.button !== 0 || !count) return
    ignoreUntil.current = 0
    const bar = e.currentTarget
    const track = bar.querySelector<HTMLElement>('.tab-track')
    const button = e.target instanceof Element ? e.target.closest('button.tab') : null
    if (!track || !button) return
    const box = track.getBoundingClientRect()
    const start = Array.from(bar.querySelectorAll('button.tab')).indexOf(button)
    if (!box.width || start < 0 || start >= count) return
    // Capture on the bar so release over a different button cannot click the first.
    try { bar.setPointerCapture(e.pointerId) } catch { return }
    clearPreview(active.current)
    active.current = { id: e.pointerId, track, box, start, x: e.clientX, y: e.clientY, sliding: false }
    track.style.setProperty('--tab-preview', start * 100 + '%')
  }

  function finish(e: PointerEvent<HTMLElement>, commit: boolean) {
    const g = active.current
    if (!g || g.id !== e.pointerId) return
    active.current = null
    clearPreview(g)
    // Some WebViews follow pointerup with a click. Keep keyboard activation intact.
    ignoreUntil.current = performance.now() + 600
    const dx = Math.abs(e.clientX - g.x)
    const dy = Math.abs(e.clientY - g.y)
    if (!commit || !count || !g.track.isConnected || dy > g.box.height) return
    if (!g.sliding && dy >= 5 && dy > dx) return
    const slot = Math.floor((e.clientX - g.box.left) * count / g.box.width)
    const target = g.sliding || dx >= 5 ? slot : g.start
    select(Math.max(0, Math.min(count - 1, target)))
  }

  function onPointerMove(e: PointerEvent<HTMLElement>) {
    const g = active.current
    if (!g || g.id !== e.pointerId) return
    const dx = e.clientX - g.x
    const dy = e.clientY - g.y
    if (!g.sliding) {
      if (Math.max(Math.abs(dx), Math.abs(dy)) < 5) return
      if (Math.abs(dy) > Math.abs(dx)) return finish(e, false)
      g.sliding = true
      g.track.setAttribute('data-sliding', '')
    }
    // Keep the grab point initially, then center the pill under the finger.
    const delta = dx * count / g.box.width
    const offset = (g.x - g.box.left) * count / g.box.width - (g.start + 0.5)
    const center = g.start + delta + offset * Math.min(1, 2 * Math.abs(delta))
    const position = Math.max(0, Math.min(count - 1, center))
    g.track.style.setProperty('--tab-preview', position * 100 + '%')
    g.track.style.setProperty('--tab-stretch', String(1 + Math.min(.13, Math.abs(delta) * .09)))
  }

  function onClickCapture(e: MouseEvent<HTMLElement>) {
    if (e.detail && performance.now() < ignoreUntil.current) {
      e.preventDefault()
      e.stopPropagation()
    }
  }

  return {
    onPointerDown, onPointerMove, onClickCapture,
    onPointerUp: (e: PointerEvent<HTMLElement>) => finish(e, true),
    onPointerCancel: (e: PointerEvent<HTMLElement>) => finish(e, false),
    onLostPointerCapture: (e: PointerEvent<HTMLElement>) => {
      if (e.target === e.currentTarget) finish(e, false)
    },
  }
}
