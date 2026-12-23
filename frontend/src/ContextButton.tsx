import { useEffect, useRef, useState, type ComponentProps } from 'react'
import { createPortal } from 'react-dom'
import { t } from './i18n'
import { pulse } from './feedback'
import { Icon, Sheet, Row } from './ui'
import { trackMailPress } from './mailGesture'

type Action = { label: string; run: () => void }
type Props = ComponentProps<'button'> & { actions: Action[]; menuTitle: string; swipeLeft?: Action; swipeRight?: Action }

export function ContextButton({ actions, menuTitle, children, onClick, swipeLeft, swipeRight, ...props }: Props) {
  const [open, setOpen] = useState(false)
  const stop = useRef<(() => void) | null>(null)
  const suppress = useRef(false)
  useEffect(() => () => { stop.current?.() }, [])

  const show = () => {
    stop.current?.()
    stop.current = null
    suppress.current = true
    setOpen(true)
  }
  const close = () => {
    setOpen(false)
    suppress.current = false
  }
  const menu = swipeRight && !actions.some(action => action.label === swipeRight.label)
    ? [...actions, swipeRight] : actions

  return <>
    {swipeRight && <span className="mail-rail mail-read" aria-hidden="true">
      <Icon name={swipeRight.label === t.markRead ? 'check' : 'mail'} />
      <span>{swipeRight.label}</span>
    </span>}
    {swipeLeft && <span className="mail-rail mail-star" aria-hidden="true">
      <Icon name="star" className={swipeLeft.label === t.starAdd ? 'fill-star' : undefined} />
      <span>{swipeLeft.label}</span>
    </span>}
    <button {...props} aria-haspopup="dialog" data-swipe={swipeLeft || swipeRight ? 'true' : undefined}
      onPointerDown={event => {
        if (!event.isPrimary || event.button !== 0 || props.disabled || open) return
        stop.current?.()
        stop.current = null
        suppress.current = false
        if (event.pointerType === 'mouse') return
        stop.current = trackMailPress(event.currentTarget, event.nativeEvent, {
          menu: show,
          onFinish: () => { stop.current = null },
          blockClick: () => { suppress.current = true },
          left: swipeLeft ? () => { pulse('change'); swipeLeft.run() } : undefined,
          right: swipeRight ? () => { pulse('change'); swipeRight.run() } : undefined,
        })
      }}
      onContextMenu={event => {
        event.preventDefault()
        if (!props.disabled && !open && (!suppress.current || event.button === 2)) {
          if (!event.currentTarget.closest('[data-dragging]')) show()
        }
      }}
      onKeyDown={event => {
        if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) {
          event.preventDefault()
          show()
        }
      }}
      onClick={event => {
        if (open || (suppress.current && event.detail !== 0)) {
          event.preventDefault()
          event.stopPropagation()
          return
        }
        onClick?.(event)
      }}
    >{children}</button>
    {open && createPortal(<Sheet title={menuTitle} onClose={close} variant="context">
      <div className="context-actions">{menu.map(action =>
        <Row key={action.label} title={action.label} onClick={() => { close(); action.run() }} />
      )}</div>
      <button type="button" className="sheet-cancel" onClick={close}>{t.cancel}</button>
    </Sheet>, document.body)}
  </>
}
