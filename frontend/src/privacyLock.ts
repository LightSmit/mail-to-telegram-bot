import { request as apiRequest } from './api'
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
  platform?: string;
  DeviceStorage?: {
    getItem(k: string, cb: (error: unknown, value?: string | null) => void): void;
    setItem(k: string, v: string, cb: (error: unknown, saved?: boolean) => void): void;
  };
  isVersionAtLeast?: (v: string) => boolean;
  onEvent?: (event: string, handler: () => void) => void;
  isActive?: boolean;
};
export const delays = [0, 1, 5, 15, 30];
export type Mode = 'pin4' | 'pin6' | 'password';
export function validSecret(mode: Mode, input: string) {
  if (mode === 'pin4') return /^[0-9]{4}$/.test(input);
  if (mode === 'pin6') return /^[0-9]{6}$/.test(input);
  const length = Array.from(input).length;
  return mode === 'password' && length >= 8 && length <= 16 && !!input.trim();
}
type Config = { minutes: number; digest: string; salt?: string; verifier?: string; mode?: Mode; record?: string };
type State = { replacing: boolean; wait: number; checking: boolean; blocked: boolean; config: Config | null; locked: boolean; busy: boolean; ready: boolean;
  error: 'network' | 'limited' | 'failed' | 'storage' | 'invalid' | null; pending: string; settings: boolean };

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
  return parseConfig(raw);
}
function parseConfig(raw: string | null): Config | null {
  if (raw === null) return null;
  try {
    const value = JSON.parse(raw);
    if (/^[a-f0-9]{64}$/.test(value.digest) && delays.includes(value.minutes)) return value;
  } catch { /* Повреждённую запись сбрасываем только после подтверждения личности. */ }
  return { minutes: 0, digest: '' };
}
const config = read();
const device = key && (app.platform === 'ios' || app.platform === 'tdesktop') && app.isVersionAtLeast?.('9.0') ? app.DeviceStorage : undefined;
const deviceKey = key.replaceAll('.', '_');
let state: State = { wait: 0, checking: !!device, blocked: !storageOK && !!initData, config, locked: !!config, busy: false, ready: false, error: null, replacing: false, pending: '', settings: false };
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
function request<T>(run: (done: (value: T) => void, fail: () => void) => void) {
  return new Promise<T>((resolve, reject) => {
    const timeout = setTimeout(() => reject(Error()), 6000);
    run(v => { clearTimeout(timeout); resolve(v); }, () => { clearTimeout(timeout); reject(Error()); });
  });
}
function persist(next: Config | null) {
  const store = device;
  if (!store) return Promise.resolve();
  return request<void>((done, fail) => store.setItem(deviceKey, JSON.stringify(next),
    (err, ok) => err || !ok ? fail() : done()));
}
function mirror(next: Config | null) {
  if (next) localStorage.setItem(key, JSON.stringify(next));
  else localStorage.removeItem(key);
}
async function loadDevice() {
  const ticket = epoch;
  const store = device;
  if (!store) return;
  try {
    const raw = await request<string | null>((done, fail) => store.getItem(deviceKey,
      (err, value) => err ? fail() : done(value ?? null)));
    if (ticket !== epoch) return;
    const next = raw === null || raw === '' ? read() : raw === 'null' ? null : parseConfig(raw);
    if (!storageOK) throw Error();
    if (!raw && next) await persist(next);
    if (ticket !== epoch) return;
    mirror(next);
    update({ checking: false, config: next, locked: !!next });
  } catch { update({ checking: false, blocked: true }); }
}
async function save(next: Config | null) {
  if (!storageOK) throw Error();
  const ticket = epoch;
  await persist(next);
  try { mirror(next); } catch {
    if (device) update({ blocked: true });
    throw Error();
  }
  clearTimeout(expiry);
  passwordData = undefined;
  update({ config: next, locked: !!next && (ticket !== epoch || hiddenAt !== null), replacing: false, pending: '', error: null });
}
async function verifyPassword(password: string, salt: string) {
  const enc = new TextEncoder();
  const material = await crypto.subtle.importKey('raw', enc.encode(password), 'PBKDF2', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256',
    salt: enc.encode(salt), iterations: 600000 }, material, 256);
  return hex(new Uint8Array(bits));
}
let passwordData: Pick<Config, 'salt' | 'record' | 'mode'> | undefined;

async function online(proof: string, ticket: number, record?: string) {
  try {
    const response = await apiRequest('/privacy/local-lock', 'POST', { proof, record });
    if (ticket !== epoch) return;
    if (response.status === 429) {
      update({ error: 'limited', wait: Number(response.headers.get('Retry-After')) || 60 });
      return;
    }
    if (response.status === 403) { update({ error: 'failed' }); return; }
    if (!response.ok) throw Error();
    const result = await response.json();
    if (record !== undefined && result?.ok === true) return true;
    if (record === undefined && typeof result?.record === 'string' && /^[a-f0-9]{96}$/.test(result.record)) {
      return result.record as string;
    }
    throw Error();
  } catch {
    if (ticket === epoch) update({ error: 'network' });
  }
}
let expiry: ReturnType<typeof setTimeout> | undefined;
function beginReset() {
  clearTimeout(expiry);
  passwordData = undefined;
  update({ replacing: true });
  expiry = setTimeout(() => { if (state.replacing) discard(); }, 180000);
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
export async function action(kind: 'password' | 'enable' | 'confirm' | 'disable' | 'unlock' | 'recover' | 'change',
  reason: string, code = '', mode: Mode = 'password') {
  if (state.pending && kind !== 'confirm') return;
  if (state.busy || state.checking || state.blocked || hiddenAt !== null) return;
  if (state.replacing) {
    if (kind !== 'password' && kind !== 'confirm') return;
  } else {
    if (state.locked && kind !== 'unlock' && kind !== 'recover') return;
    if ((kind === 'enable' || kind === 'password' || kind === 'confirm') && state.config) return;
  }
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
      if (ticket !== epoch || hiddenAt !== null) return;
      if (hash !== state.config?.digest) { update({ error: 'invalid' }); return; }
      beginReset();
      return;
    }
    if (kind === 'confirm') {
      if (!state.pending || (state.replacing && !passwordData)) return;
      if (code.trim().toLowerCase() !== state.pending.slice(-8)) { update({ error: 'invalid' }); return; }
      const hash = await digest(state.pending);
      if (ticket === epoch) await save({ digest: hash, minutes: state.config?.minutes ?? 0, ...passwordData });
      return;
    }
    if (kind === 'password') {
      if (!validSecret(mode, code)) throw Error();
      const salt = hex(crypto.getRandomValues(new Uint8Array(16)));
      const proof = await verifyPassword(code, salt);
      if (ticket !== epoch) return;
      const record = await online(proof, ticket);
      if (ticket !== epoch || typeof record !== 'string') return;
      passwordData = { salt, record, mode };
      update({ pending: hex(crypto.getRandomValues(new Uint8Array(16))) });
      return;
    }
    const current = state.config;
    if (current?.salt) {
      const proof = await verifyPassword(code, current.salt);
      if (ticket !== epoch) return;
      if (current.mode || current.record) {
        if (!current.record) throw Error();
        const ok = await online(proof, ticket, current.record);
        if (ticket !== epoch || ok !== true) return;
      } else if (proof !== current.verifier) { update({ error: 'failed' }); return; }
      if (kind === 'disable') await save(null);
      else if (kind === 'change') beginReset();
      else update({ locked: false });
      return;
    }
    passwordData = undefined;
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
    } else if (kind === 'change') beginReset();
    else if (kind === 'disable') await save(null);
    else update({ locked: false });
  } catch {
    if (ticket === epoch) update({ error: kind === 'confirm' || kind === 'disable' ? 'storage' : 'failed' });
  } finally {
    if (ticket === epoch) { cancel(); update({ busy: false }); }
  }
}
export function discard() {
  if (state.checking || (state.locked && !state.replacing)) return;
  clearTimeout(expiry);
  passwordData = undefined;
  cancel();
  update({ replacing: false, pending: '', error: null, busy: false });
}
export async function setDelay(minutes: number) {
  if (!state.replacing && state.config && !state.locked && !state.busy && delays.includes(minutes)) {
    const next = { ...state.config, minutes };
    update({ busy: true });
    try { await save(next); } catch { update({ error: 'storage' }); }
    finally { update({ busy: false }); }
  }
}
export function lock() {
  if (!state.config) return;
  cancel();
  update({ locked: true, replacing: false, pending: '', busy: false, error: null });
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
    if (state.replacing || state.pending || (!state.config && state.busy)) discard();
    if (state.locked && state.config?.salt && state.busy) lock();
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
    clearTimeout(expiry); passwordData = undefined;
    if (device) { cancel(); update({ checking: true, replacing: false, busy: false, pending: '' }); void loadDevice(); return; }
    cancel();
    const next = read();
    update({ config: next, locked: !!next, busy: false, replacing: false, pending: '', error: null });
  });
  app.onEvent?.('deactivated', () => { inactive = true; visibility(); });
  app.onEvent?.('activated', () => { inactive = false; visibility(); init(); });
  visibility();
  void loadDevice();
  init();
}
