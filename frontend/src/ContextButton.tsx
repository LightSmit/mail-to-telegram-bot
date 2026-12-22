import { useEffect, useRef, useState, type ComponentProps } from 'react'
import { createPortal } from 'react-dom'
import { t } from './i18n'
import { Sheet, Row } from './ui'

type Action = { label: string; run: () => void };
type Props = ComponentProps<'button'> & { actions: Action[]; menuTitle: string; swipeLeft?: Action; swipeRight?: Action };
export function ContextButton({ actions, menuTitle, children, onClick, swipeLeft, swipeRight, ...props }: Props) {
  const [open, setOpen] = useState(false);
  const [offset, setOffset] = useState(0);
  const gesture = useRef<{ id: number; x: number; y: number; horizontal: boolean; blocked: boolean; dx: number } | null>(null);
  const timer = useRef<number | undefined>(undefined);
  const start = useRef({ x: 0, y: 0 });
  const suppress = useRef(false);
  const cancel = () => window.clearTimeout(timer.current);
  useEffect(() => () => window.clearTimeout(timer.current), []);
  const show = () => { cancel(); suppress.current = true; setOpen(true); };
  const finish = (commit: boolean) => {
    cancel();
    const g = gesture.current; gesture.current = null; setOffset(0);
    if (!g?.horizontal) return;
    suppress.current = true;
    if (commit && Math.abs(g.dx) >= 76) {
      const action = g.dx > 0 ? swipeRight : swipeLeft;
      if (action) { try { navigator.vibrate?.(12); } catch { /* optional */ } action.run(); }
    }
  };
  return <>
    <button {...props} aria-haspopup="dialog" data-swipe={swipeLeft || swipeRight ? "true" : undefined} style={{ ...props.style, transform: offset ? `translateX(${offset}px)` : props.style?.transform, transition: offset ? "none" : undefined }}
      onPointerDown={event => {
        cancel(); suppress.current = false;
        if (event.pointerType === 'mouse' || !event.isPrimary || props.disabled) return;
        start.current = { x: event.clientX, y: event.clientY };
        gesture.current = swipeLeft || swipeRight ? { id: event.pointerId, x: event.clientX, y: event.clientY, horizontal: false, blocked: false, dx: 0 } : null;
        timer.current = window.setTimeout(show, 500);
      }}
      onPointerMove={event => {
        if (Math.hypot(event.clientX-start.current.x,event.clientY-start.current.y)>10) cancel();
        const g = gesture.current;
        if (!g || g.id !== event.pointerId || g.blocked || open || (suppress.current && !g.horizontal)) return;
        const dx = event.clientX-g.x, dy = event.clientY-g.y;
        if (!g.horizontal) {
          if (Math.abs(dy)>10 && Math.abs(dy)>=Math.abs(dx)) { g.blocked=true; return; }
          if (Math.abs(dx)<12 || Math.abs(dx)<Math.abs(dy)*1.3) return;
          g.horizontal=true; cancel(); suppress.current=true;
          event.currentTarget.setPointerCapture(event.pointerId);
        }
        g.dx = dx > 0 && !swipeRight || dx < 0 && !swipeLeft ? 0 : dx;
        setOffset(Math.max(-96, Math.min(96,g.dx)));
      }}
      onPointerUp={() => finish(true)} onPointerCancel={() => finish(false)} onLostPointerCapture={() => finish(false)} onPointerLeave={() => { cancel(); if (!gesture.current?.horizontal) gesture.current=null; }}
      onContextMenu={event => { event.preventDefault(); if (!props.disabled) show(); }}
      onKeyDown={event => { if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) { event.preventDefault(); show(); } }}
      onClick={event => { if (suppress.current) { suppress.current=false; event.preventDefault(); return; } onClick?.(event); }}
    >{offset !== 0 && <span className={offset > 0 ? "swipe-label swipe-label-right" : "swipe-label swipe-label-left"} aria-hidden="true">{offset > 0 ? swipeRight?.label : swipeLeft?.label}</span>}{children}</button>
    {open && createPortal(<Sheet title={menuTitle} onClose={() => { setOpen(false); suppress.current=false; }}>
      <div className="context-actions">{actions.map(action => <Row key={action.label} title={action.label} onClick={() => { setOpen(false); suppress.current=false; action.run(); }} />)}</div>
      <button type="button" className="sheet-cancel" onClick={() => { setOpen(false); suppress.current=false; }}>{t.cancel}</button>
    </Sheet>, document.body)}
  </>;
}
