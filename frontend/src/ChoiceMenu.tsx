import { useEffect, useId, useRef } from 'react'
import { Icon } from './ui'
import { t } from './i18n'
import { pulse } from './feedback'

interface Props<T extends string | number> {
  label: string
  value: T
  options: readonly { value: T; label: string }[]
  disabled?: boolean
  className?: string
  onChange: (value: T) => void
}

export function ChoiceMenu<T extends string | number>({ label, value, options, disabled, className = '', onChange }: Props<T>) {
  const title = useId()
  const ref = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    const close = () => {
      if (ref.current?.open) ref.current.close()
    }
    window.addEventListener('resize', close)
    document.addEventListener('visibilitychange', close)
    return () => {
      window.removeEventListener('resize', close)
      document.removeEventListener('visibilitychange', close)
    }
  }, [])
  const current = options.find(item => item.value === value)
  if (typeof HTMLDialogElement === 'undefined' || typeof HTMLDialogElement.prototype.showModal !== 'function') {
    return <select className={className} value={value} aria-label={label} disabled={disabled}
      onChange={event => {
        const item = options.find(entry => String(entry.value) === event.target.value)
        if (item) onChange(item.value)
      }}>
      {options.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
    </select>
  }

  function show(trigger: HTMLButtonElement) {
    const panel = ref.current
    if (!panel || panel.open || disabled) return
    const box = trigger.getBoundingClientRect()
    panel.showModal()
    const { clientWidth: width, clientHeight: height } = document.documentElement
    const x = Math.min(width - panel.offsetWidth - 12, box.right - panel.offsetWidth)
    const below = box.bottom + 6
    const above = box.top - panel.offsetHeight - 6
    const y = below + panel.offsetHeight + 12 <= height ? below : above >= 12 ? above : (height - panel.offsetHeight) / 2
    panel.style.left = Math.max(12, x) + 'px'
    panel.style.top = Math.max(12, y) + 'px'
    panel.querySelector<HTMLButtonElement>('[aria-pressed="true"]')?.focus()
  }

  return <>
    <button className={'choice-trigger ' + className} type="button" disabled={disabled} aria-haspopup="dialog"
      aria-label={label + ' · ' + (current?.label ?? value)} onClick={event => show(event.currentTarget)}>
      <span>{current?.label ?? value}</span>
      <svg width="14" height="18" viewBox="0 0 14 18" fill="none" stroke="currentColor" strokeWidth="1.8"
        strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m3 6 4-4 4 4M3 12l4 4 4-4" /></svg>
    </button>
    <dialog ref={ref} className="choice-panel" aria-labelledby={title}
      onClick={event => { if (event.target === event.currentTarget) event.currentTarget.close() }}
      onKeyDown={event => {
        const keys = ['ArrowUp', 'ArrowDown', 'Home', 'End']
        if (!keys.includes(event.key)) return
        event.preventDefault()
        const buttons = Array.from(event.currentTarget.querySelectorAll<HTMLButtonElement>('button[aria-pressed]'))
        const index = buttons.findIndex(button => button === document.activeElement)
        const offset = event.key === 'ArrowUp' ? -1 : 1
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1 :
          (index + offset + buttons.length) % buttons.length
        buttons[next]?.focus()
      }}>
      <div>
        <div className="choice-heading">
          <strong id={title}>{label}</strong>
          <button type="button" aria-label={t.close} onClick={() => ref.current?.close()}><Icon name="close" size={16} /></button>
        </div>
        {options.map(item => (
          <button type="button" key={item.value} disabled={disabled} aria-pressed={item.value === value}
            onClick={() => {
              ref.current?.close()
              if (value !== item.value && !disabled) {
                pulse('change')
                onChange(item.value)
              }
            }}>
            <span>{item.label}</span>
            {value === item.value && <Icon name="check" size={19} />}
          </button>
        ))}
      </div>
    </dialog>
  </>
}
