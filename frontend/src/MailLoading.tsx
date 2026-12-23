export function MailLoading({ label, letter = false }: { label: string; letter?: boolean }) {
  return (
    <div role="status" className={letter ? 'loading-mail loading-letter' : 'loading-mail'}>
      <span className="loading-label">{label}</span>
      <div aria-hidden="true" className="loading-lines">
        {[0, 1, 2].map(n => <div key={n}><b /><span><i /><i /></span></div>)}
      </div>
    </div>
  )
}
