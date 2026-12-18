import { useLayoutEffect, useRef, useState } from 'react'
import { t } from './i18n'
import { openMailLink, type MailTarget } from './mailLinks'

function MailLinkRow({ item }: { item: MailTarget }) {
  const [copied, setCopied] = useState(false)
  const [manual, setManual] = useState(false)
  const [failed, setFailed] = useState(false)
  const url = item.url
  if (!url) return <section>
    {item.label && <bdi>{item.label}</bdi>}
    <small>{t.mailLinkMissing}</small>
  </section>

  const href = url.href
  const destination = url.host ? url.origin : url.protocol
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(href)
      setCopied(true)
    } catch {
      setManual(true)
    }
  }

  return <section>
    {item.label && <bdi>{item.label}</bdi>}
    <strong dir="ltr">{destination}</strong>
    <div className="mail-url-actions">
      <button type="button" className="primary" onClick={() => {
        try { openMailLink(href) } catch { setFailed(true) }
      }}>{t.openMailUrl}</button>
      <button type="button" className="secondary" onClick={copy}>
        {copied ? t.copiedShort : t.copy}
      </button>
    </div>
    {failed && <small role="alert">{t.mailOpenFailed}</small>}
    {manual && <>
      <small role="status">{t.mailCopyManually}</small>
      <input type="text" readOnly dir="ltr" value={href} aria-label={t.mailCopyManually}
        onFocus={event => event.currentTarget.select()} onClick={event => event.currentTarget.select()} />
    </>}
  </section>
}

export function MailLinkPanel({ items, dismiss }: { items: MailTarget[]; dismiss: () => void }) {
  const ref = useRef<HTMLDialogElement>(null)
  const [limit, setLimit] = useState(20)
  useLayoutEffect(() => {
    const panel = ref.current
    if (!panel || panel.open) return
    if (typeof panel.showModal === 'function') panel.showModal()
    else panel.setAttribute('open', '')
  }, [])

  return <dialog ref={ref} className="mail-url-panel" aria-label={t.mailUrls}
    onCancel={dismiss} onClick={event => { if (event.target === event.currentTarget) dismiss() }}>
    <header>
      <strong>{t.mailUrls}</strong>
      <button type="button" className="link-button" onClick={dismiss}>{t.close}</button>
    </header>
    <div className="mail-url-list">
      {items.slice(0, limit).map((item, index) => <MailLinkRow key={index} item={item} />)}
      {items.length > limit && <button className="secondary" type="button"
        onClick={() => setLimit(value => value + 20)}>{t.moreMailUrls}</button>}
    </div>
  </dialog>
}
