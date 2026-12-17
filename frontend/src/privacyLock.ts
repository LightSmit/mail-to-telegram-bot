import WebApp from './twa'
import { initData } from './telegram'

type Bio = {
  isInited: boolean;
  isBiometricAvailable: boolean;
  biometricType: string;
  isAccessGranted: boolean;
  isAccessRequested: boolean;
  init: (done: () => void) => void;
  requestAccess: (options: { reason: string }, done: (ok: boolean) => void) => void;
  authenticate: (options: { reason: string }, done: (ok: boolean) => void) => void;
  openSettings: () => void;
};
const app = WebApp as unknown as {
  BiometricManager?: Bio;
  isVersionAtLeast?: (v: string) => boolean;
  onEvent?: (event: string, handler: () => void) => void;
  isActive?: boolean;
};
export const delays = [0, 1, 5, 15, 30];
type Config = { minutes: number; digest: string };
type State = { config: Config | null; locked: boolean; busy: boolean; ready: boolean;
  error: 'failed' | 'storage' | 'invalid' | null; pending: string; settings: boolean };

// Идентификатор нужен только для выбора локальных настроек. API проверяет initData отдельно.
function namespace() {
  try {
    const raw = new URLSearchParams(initData).get('user');
    const id = raw && JSON.parse(raw)?.id;
    return Number.isSafeInteger(id) && id > 0 ? 'frommail.lock.v1.' + id : '';
  } catch { return ''; }
}
const key = namespace();
let storageOK = Boolean(key);
function read(): Config | null {
  if (!key) return null;
  let raw: string | null;
  try { raw = localStorage.getItem(key); } catch { storageOK = false; return null; }
  if (raw === null) return null;
  try {
    const value = JSON.parse(raw);
    if (/^[a-f0-9]{64}$/.test(value.digest) && delays.includes(value.minutes)) return value;
  } catch { /* Повреждённую запись сбрасываем только после подтверждения личности. */ }
  return { minutes: 0, digest: '' };
}
const config = read();
let state: State = { config, locked: !!config, busy: false, ready: false, error: null, pending: '', settings: false };
const listeners = new Set<() => void>();
export function subscribe(fn: () => void) {
  listeners.add(fn);
  return () => { listeners.delete(fn); };
}
export function snapshot() { return state; }
function update(patch: Partial<State>) {
  state = { ...state, ...patch };
  listeners.forEach(fn => fn());
}
let bio: Bio | undefined;
export function deviceType() { return bio?.biometricType; }
let epoch = 0;
let watchdog: ReturnType<typeof setTimeout> | undefined;
function cancel() { epoch++; clearTimeout(watchdog); }
function save(next: Config | null) {
  if (!storageOK) throw Error();
  if (next) localStorage.setItem(key, JSON.stringify(next));
  else localStorage.removeItem(key);
  update({ config: next, locked: false, pending: '', error: null });
}
function hex(bytes: Uint8Array) {
  return Array.from(bytes, n => n.toString(16).padStart(2, '0')).join('');
}
async function digest(code: string) {
  return hex(new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(code))));
}
function promptBio(run: (done: (ok: boolean) => void) => void) {
  return new Promise<boolean>(resolve => run(resolve));
}
let hiddenAt: number | null = null;
export async function action(kind: 'enable' | 'confirm' | 'disable' | 'unlock' | 'recover', reason: string, code = '') {
  if (state.busy || hiddenAt !== null) return;
  if (state.locked && kind !== 'unlock' && kind !== 'recover') return;
  if (kind === 'enable' && state.config) return;
  cancel();
  const ticket = epoch;
  update({ busy: true, error: null });
  watchdog = setTimeout(() => {
    cancel();
    update({ busy: false, error: 'failed' });
  }, 45000);
  try {
    if (kind === 'recover') {
      const hash = await digest(code.replace(/[\s-]/g, '').toLowerCase());
      if (ticket !== epoch) return;
      if (hash !== state.config?.digest) { update({ error: 'invalid' }); return; }
      save(null);
      return;
    }
    if (kind === 'confirm') {
      if (!state.pending || state.config) return;
      const hash = await digest(state.pending);
      if (ticket === epoch) save({ digest: hash, minutes: 0 });
      return;
    }
    const manager = bio;
    if (!manager?.isBiometricAvailable || !state.ready) throw Error();
    if (!manager.isAccessGranted) {
      const allowed = await promptBio(done => manager.requestAccess({ reason }, done));
      if (ticket !== epoch) return;
      update({ settings: !allowed });
      if (!allowed) throw Error();
    }
    const ok = await promptBio(done => manager.authenticate({ reason }, done));
    if (ticket !== epoch) return;
    if (!ok) throw Error();
    if (kind === 'enable') {
      update({ pending: hex(crypto.getRandomValues(new Uint8Array(16))) });
    } else if (kind === 'disable') save(null);
    else update({ locked: false });
  } catch {
    if (ticket === epoch) update({ error: kind === 'confirm' || kind === 'disable' ? 'storage' : 'failed' });
  } finally {
    if (ticket === epoch) { cancel(); update({ busy: false }); }
  }
}
export function discard() {
  if (state.locked) return;
  cancel();
  update({ pending: '', error: null, busy: false });
}
export function setDelay(minutes: number) {
  if (state.config && !state.locked && !state.busy && delays.includes(minutes)) {
    try { save({ ...state.config, minutes }); } catch { update({ error: 'storage' }); }
  }
}
export function lock() {
  if (!state.config) return;
  cancel();
  update({ locked: true, pending: '', busy: false, error: null });
}
export function permissions() {
  try { bio?.openSettings(); } catch { update({ error: 'failed' }); }
}
let timer: ReturnType<typeof setTimeout> | undefined;
let inactive = app.isActive === false;
let away = false;
function visibility() {
  if (document.hidden || inactive || away) {
    if (hiddenAt !== null) return;
    hiddenAt = Date.now();
    if (state.pending || (!state.config && state.busy)) discard();
    if (!state.config) return;
    document.documentElement.classList.add('mail-covered');
    if (!state.locked) {
      if (state.busy || !state.config.minutes) lock();
      else timer = setTimeout(lock, state.config.minutes * 60000);
    }
  } else {
    clearTimeout(timer);
    if (hiddenAt !== null && state.config && !state.locked) {
      const elapsed = Date.now() - hiddenAt;
      if (elapsed < 0 || elapsed >= state.config.minutes * 60000) lock();
    }
    hiddenAt = null;
    document.documentElement.classList.remove('mail-covered');
  }
}
function init() {
  try {
    if (!storageOK || !window.crypto?.subtle || !app.isVersionAtLeast?.('7.2')) return;
    const manager = app.BiometricManager;
    if (!manager) return;
    bio = manager;
    const ready = () => update({ ready: manager.isBiometricAvailable,
      settings: manager.isAccessRequested && !manager.isAccessGranted });
    if (manager.isInited) ready();
    else manager.init(ready);
  } catch { update({ ready: false }); }
}
export function startPrivacy() {
  document.addEventListener('visibilitychange', visibility);
  window.addEventListener('pagehide', () => { away = true; visibility(); });
  window.addEventListener('pageshow', () => { away = false; visibility(); });
  window.addEventListener('storage', event => {
    if (event.key !== key && event.key !== null) return;
    cancel();
    const next = read();
    update({ config: next, locked: !!next, busy: false, pending: '', error: null });
  });
  app.onEvent?.('deactivated', () => { inactive = true; visibility(); });
  app.onEvent?.('activated', () => { inactive = false; visibility(); init(); });
  visibility();
  init();
}
