import { useEffect, useRef, useState, type ComponentProps } from 'react'
import { createPortal } from 'react-dom'
import { t } from './i18n'
import { Sheet, Row } from './ui'

type Action = { label: string; run: () => void };
type Props = ComponentProps<'button'> & { actions: Action[]; menuTitle: string };
export function ContextButton({ actions, menuTitle, children, onClick, ...props }: Props) {
  const [open, setOpen] = useState(false);
  const timer = useRef<number | undefined>(undefined);
  const start = useRef({ x: 0, y: 0 });
  const suppress = useRef(false);
  const cancel = () => window.clearTimeout(timer.current);
  useEffect(() => () => window.clearTimeout(timer.current), []);
  const show = () => { cancel(); suppress.current = true; setOpen(true); };
  return <>
    <button {...props} aria-haspopup="dialog"
      onPointerDown={event => {
        cancel(); suppress.current = false;
        if (event.pointerType === 'mouse' || !event.isPrimary || props.disabled) return;
        start.current = { x: event.clientX, y: event.clientY };
        timer.current = window.setTimeout(show, 500);
      }}
      onPointerMove={event => { if (Math.hypot(event.clientX-start.current.x,event.clientY-start.current.y)>10) cancel(); }}
      onPointerUp={cancel} onPointerCancel={cancel} onPointerLeave={cancel}
      onContextMenu={event => { event.preventDefault(); if (!props.disabled) show(); }}
      onKeyDown={event => { if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) { event.preventDefault(); show(); } }}
      onClick={event => { if (suppress.current) { suppress.current=false; event.preventDefault(); return; } onClick?.(event); }}
    >{children}</button>
    {open && createPortal(<Sheet title={menuTitle} onClose={() => { setOpen(false); suppress.current=false; }}>
      <div className="context-actions">{actions.map(action => <Row key={action.label} title={action.label} onClick={() => { setOpen(false); suppress.current=false; action.run(); }} />)}</div>
      <button type="button" className="sheet-cancel" onClick={() => { setOpen(false); suppress.current=false; }}>{t.cancel}</button>
    </Sheet>, document.body)}
  </>;
}
