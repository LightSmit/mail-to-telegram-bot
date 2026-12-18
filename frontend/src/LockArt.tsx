import { useState } from 'react'
import { Sky } from './Sky'
import { loadSkyEnabled } from './skySettings'

export function LockArt() {
  const [sky] = useState(loadSkyEnabled)
  return (
    <>
      {sky && <Sky />}
      <div className="lock-emblem" aria-hidden="true">
        <svg viewBox="0 0 64 64" width="62" height="62" fill="none" stroke="currentColor"
          strokeLinecap="round" strokeLinejoin="round" strokeWidth="3.3">
          <path className="lock-shackle" d="M19 30V20a13 13 0 0 1 26 0v10" />
          <rect x="11.5" y="26" width="41" height="31" rx="10" fill="currentColor" fillOpacity=".12" />
          <path d="M14 31 29 42q3 2 6 0l15-11" />
        </svg>
      </div>
    </>
  )
}
