import WebApp from './twa'

type MobileApp = {
  platform?: string
  isVersionAtLeast?: (version: string) => boolean
  HapticFeedback?: {
    selectionChanged: () => void
    impactOccurred: (style: 'soft') => void
  }
}

const app = WebApp as unknown as MobileApp
const key = 'frommail.haptics'

function supported() {
  try {
    return ['ios', 'android', 'android_x'].includes(app.platform ?? '') &&
      !!app.isVersionAtLeast?.('6.1') && !!app.HapticFeedback
  } catch {
    return false
  }
}

export const hasFeedback = supported()

function preference() {
  try {
    return localStorage.getItem(key) !== 'off'
  } catch {
    return true
  }
}

let enabled = hasFeedback && preference()

export function feedbackEnabled() {
  return enabled
}

export function pulse(kind: 'change' | 'tap') {
  if (!enabled) return
  try {
    if (kind === 'change') app.HapticFeedback?.selectionChanged()
    else app.HapticFeedback?.impactOccurred('soft')
  } catch {
    // Older clients may expose the bridge without supporting the hardware.
  }
}

export function saveFeedback(value: boolean) {
  enabled = hasFeedback && value
  try {
    localStorage.setItem(key, enabled ? 'on' : 'off')
  } catch {
    // Keep the in-memory preference for this window.
  }
  if (enabled) pulse('tap')
}
