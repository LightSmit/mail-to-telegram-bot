import { useRef, useState } from 'react'
import { lang } from './i18n'
import { action, validSecret } from './privacyLock'

type Props = {
  mode: 'pin4' | 'pin6'
  busy: boolean
  failed: boolean
  label: string
  reason: string
}

export function PinEntry({ mode, busy, failed, label, reason }: Props) {
  const [digits, setDigits] = useState('')
  const checking = useRef(false)
  const length = mode === 'pin4' ? 4 : 6
  const ru = lang === 'ru'

  async function enter(next: string) {
    if (busy || checking.current || !/^[0-9]*$/.test(next) || next.length > length) return
    setDigits(next)
    if (!validSecret(mode, next)) return
    checking.current = true
    try {
      await action('unlock', reason, next, mode)
    } finally {
      checking.current = false
      setDigits('')
    }
  }

  return <div className="pin-entry" aria-busy={busy}>
    <span role="status">{busy ? (ru ? 'Проверяем…' : 'Checking…') : label}</span>
    <div className="pin-pad" data-invalid={failed && !busy && !digits}>
      <input type="password" inputMode="numeric" autoComplete="off" autoCapitalize="none" spellCheck={false}
        readOnly={busy} aria-label={label} aria-invalid={failed && !digits}
        value={digits} onChange={event => void enter(event.currentTarget.value)}
        onPaste={event => {
          event.preventDefault()
          const value = event.clipboardData.getData('text').trim()
          if (validSecret(mode, value)) void enter(value)
        }} />
      <span className="pin-dots" aria-hidden="true">
        {Array.from({ length }, (_, i) => <span key={i} data-filled={i < digits.length} />)}
      </span>
    </div>
    <small>{ru ? 'Введите PIN для разблокировки' : 'Enter your PIN to unlock'}</small>
  </div>
}
