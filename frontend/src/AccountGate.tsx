import WebApp from './twa'
import { LockArt } from './LockArt'
import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react'
import { request, setSession, stateToken } from './api'
import { lang } from './i18n'
import { Group, Row } from './ui'

const ru = lang === 'ru';
type Device = { id: string; label: string; seen: number; expires: number; current: boolean; trusted: boolean };
type Reply = { devices?: Device[]; status: string; token?: string; salt?: string; seconds?: number };
const Context = createContext<{ enabled: boolean; refresh: () => void }>({ enabled: false, refresh: () => {} });
const hex = (bytes: Uint8Array) => Array.from(bytes, n => n.toString(16).padStart(2, '0')).join('');
const random = () => hex(crypto.getRandomValues(new Uint8Array(32)));
async function proof(password: string, salt: string) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey('raw', enc.encode(password), 'PBKDF2', false, ['deriveBits']);
  return hex(new Uint8Array(await crypto.subtle.deriveBits({
    name: 'PBKDF2', hash: 'SHA-256', iterations: 600000, salt: enc.encode(salt),
  }, key, 256)));
}
async function send(op: string, fields = {}): Promise<Reply> {
  const res = await request('/account-lock', 'POST', { op, ...fields });
  if (!res.ok) throw Error();
  return await res.json();
}

function Form({ op, salt, done, target }: { target?: string; op: string; salt: string; done: (reply: Reply) => void }) {
  const [password, setPassword] = useState('');
  const [remember, setRemember] = useState(false);
  const [again, setAgain] = useState('');
  const [code, setCode] = useState('');
  const [suffix, setSuffix] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const mounted = useRef(true);
  useEffect(() => { mounted.current = true; return () => { mounted.current = false; }; }, []);
  const setup = op === 'enable';
  const reset = op === 'recover';
  const label = reset ? (ru ? 'Код восстановления аккаунта' : 'Account recovery code')
    : (ru ? 'Пароль аккаунта' : 'Account password');
  async function submit() {
    if (busy) return;
    if (setup && !code) { setCode(random()); return; }
    setBusy(true);
    setError('');
    try {
      const currentSalt = setup ? random() : salt;
      const result = await send(op, reset ? { recovery: password.replace(/[\s-]/g, '').toLowerCase() }
        : { salt: currentSalt, target, remember, label: String(WebApp.platform || 'Telegram'), proof: await proof(password, currentSalt), recovery: code });
      if (!mounted.current) return;
      if (result.status === 'revoked' || result.status === 'open' || result.status === 'off' || result.status === 'enabled') done(result);
      else if (result.status === 'wait') setError((ru ? 'Повторите через ' : 'Retry in ') + result.seconds + ' s');
      else setError(ru ? 'Проверьте данные или перезапустите приложение.' : 'Check input or reopen the app.');
    } catch { setError(ru ? 'Ошибка связи. Откройте приложение заново.' : 'Connection error. Reopen the app.'); }
    finally { setBusy(false); }
  }
  return <form className="lock-form" onSubmit={e => { e.preventDefault(); void submit(); }}>
    {setup && <small>{ru ? 'Отдельный пароль на всех устройствах, 12–128 символов. Сохраните его и новый код отдельно от Telegram. Без обоих доступ будет потерян.' :
      'Separate password on all devices, 12–128 characters. Save it and the new code outside Telegram. Losing both locks you out.'}</small>}
    {reset && <small>{ru ? 'Код отключит серверный пароль на всех устройствах. Локальный код сюда не подходит.' : 'This disables the server password everywhere. Local codes do not work here.'}</small>}
    {!code ? <>
      <input type="password" autoComplete="off" placeholder={label} aria-label={label} required maxLength={128}
        value={password} onChange={e => setPassword(e.target.value)} />
      {setup && <input type="password" autoComplete="off" placeholder={ru ? 'Повторите пароль' : 'Repeat password'}
        value={again} onChange={e => setAgain(e.target.value)} />}
    </> : <>
      <strong>{ru ? 'Код восстановления аккаунта' : 'Account recovery code'}</strong>
      <code>{code.match(/.{8}/g)?.join('-')}</code>
      <input placeholder={ru ? 'Последние 8 знаков кода' : 'Last 8 characters'} autoComplete="off" value={suffix}
        onChange={e => setSuffix(e.target.value)} />
    </>}
    {op === 'unlock' && <label>
      <input type="checkbox" style={{ width: 'auto' }} checked={remember} onChange={e => setRemember(e.target.checked)} />
      {ru ? ' Запомнить на 30 дней на этом личном устройстве' : ' Trust this personal device for 30 days'}
      <small style={{ display: 'block' }}>{ru ? 'В этом браузере пароль аккаунта запрашиваться не будет. Включите локальную блокировку.' :
        'This browser can skip the account password. Enable a local lock.'}</small>
    </label>}
    {error && <small role="alert">{error}</small>}
    <button className="primary big" disabled={busy || !password || (setup && (password.trim().length < 12 ||
      password !== again || (!!code && suffix !== code.slice(-8))))}>
      {busy ? '…' : setup && !code ? (ru ? 'Получить код' : 'Generate code') :
        reset || op === 'disable' ? (ru ? 'Отключить защиту аккаунта' : 'Disable account lock') :
        (ru ? 'Подтвердить' : 'Confirm')}
    </button>
  </form>;
}

function Devices() {
  const [list, setList] = useState<Device[]>();
  const [salt, setSalt] = useState('');
  const [target, setTarget] = useState('');
  const [error, setError] = useState(false);
  async function load() {
    setError(false);
    setTarget('');
    try {
      const r = await send('devices');
      if (r.status !== 'open' || !r.devices || !r.salt) throw Error();
      setSalt(r.salt);
      setList(r.devices);
    } catch { setError(true); }
  }
  const date = (v: number) => new Date(v).toLocaleString(ru ? 'ru-RU' : 'en-US');
  const selected = list?.find(d => d.id === target);
  return <>
    <Row accent title={list ? (ru ? 'Обновить список' : 'Refresh list') : (ru ? 'Мои устройства' : 'My devices')}
      onClick={() => void load()} />
    {error && <p role="alert">{ru ? 'Не удалось загрузить сеансы' : 'Unable to load sessions'}</p>}
    {list?.map(d => <Row key={d.id}
      title={(d.label || 'Telegram') + (d.current ? (ru ? ' · текущий сеанс' : ' · current') : '')}
      subtitle={(ru ? 'Активность ' : 'Active ') + date(d.seen) +
        (d.trusted ? (ru ? ' · Доверие до ' : ' · Trusted until ') : (ru ? ' · Сеанс до ' : ' · Session until ')) + date(d.expires)}
      onClick={d.current ? undefined : () => setTarget(d.id)} />)}
    {list && list.length > 1 && <Row danger title={ru ? 'Завершить все другие сеансы' : 'End all other sessions'}
      onClick={() => setTarget('others')} />}
    {target && <>
      <p className="privacy-code">{target === 'others' ? (ru ? 'Отозвать все другие сеансы и доверие?' : 'Revoke all other sessions and trust?')
        : (ru ? 'Завершить сеанс и отозвать доверие · ' : 'End session and revoke trust · ') + selected?.label}</p>
      <Form key={target} op="revoke" target={target} salt={salt} done={() => void load()} />
      <Row title={ru ? 'Отмена' : 'Cancel'} onClick={() => setTarget('')} />
    </>}
  </>;
}

export function AccountSettings() {
  const { enabled, refresh } = useContext(Context);
  const [show, setShow] = useState(false);
  const [salt, setSalt] = useState('');
  async function toggle() {
    if (show) { setShow(false); return; }
    if (enabled) {
      try {
        const r = await send('status');
        if (r.status !== 'open' || !r.salt) return refresh();
        setSalt(r.salt);
      } catch { return refresh(); }
    }
    setShow(true);
  }
  return <Group icon="shield" title={ru ? 'Защита аккаунта' : 'Account protection'}>
    <Row title={enabled ? (ru ? 'Отключить серверный пароль' : 'Disable server password') :
      (ru ? 'Включить серверный пароль' : 'Enable server password')}
      subtitle={ru ? 'Все устройства · сессия 15 минут · сообщения в чате остаются видимыми' :
        'All devices · 15 minute session · chat messages remain visible'} onClick={() => void toggle()} />
    {show && <Form op={enabled ? 'disable' : 'enable'} salt={salt} done={refresh} />}
    {enabled && <Devices />}
    {enabled && <Row title={ru ? 'Выйти и забыть это устройство' : 'End session'} onClick={refresh} />}
  </Group>;
}

export function AccountGate({ children }: { children: ReactNode }) {
  const [state, setState] = useState<Reply>({ status: 'loading' });
  const [reset, setReset] = useState(false);
  useEffect(() => {
    let alive = true;
    function refresh() { window.location.reload(); }
    window.addEventListener('mail-session-expired', refresh);
    void send('resume').then(r => {
      if (!alive) return;
      if (r.status === 'open' && r.token) setSession(r.token);
      setState(r);
    })
      .catch(() => { if (alive) setState({ status: 'error' }); });
    return () => {
      alive = false;
      window.removeEventListener('mail-session-expired', refresh);
      if (stateToken()) void send('logout').catch(() => {});
      setSession('');
    };
  }, []);
  useEffect(() => {
    if (state.status !== 'open') return;
    const timeout = setTimeout(() => window.location.reload(), 900000);
    let live = true;
    const poll = setInterval(() => {
      void send('status').then(r => {
        if (live && r.status !== 'open') window.location.reload();
      }).catch(() => {});
    }, 30000);
    return () => { live = false; clearTimeout(timeout); clearInterval(poll); };
  }, [state.status]);
  function refresh() {
    setState({ status: 'loading' });
    const closing = stateToken() ? send('signout') : Promise.resolve();
    setSession('');
    void closing.catch(() => {}).finally(() => window.location.reload());
  }
  if (state.status === 'off' || state.status === 'open') return (
    <Context.Provider value={{ enabled: state.status === 'open', refresh }}>{children}</Context.Provider>
  );
  return <main className="privacy-gate"><section>
    {state.status === 'locked' && <LockArt />}
    <h1>{ru ? 'Защита аккаунта' : 'Account protection'}</h1>
    {state.status === 'locked' ? <>
      <Form key={String(reset)} op={reset ? 'recover' : 'unlock'} salt={state.salt ?? ''}
        done={r => { setSession(r.token ?? ''); setState(r); }} />
      <button className="link-button" onClick={() => setReset(!reset)}>
        {reset ? (ru ? 'Назад' : 'Back') : (ru ? 'Восстановить доступ' : 'Recover access')}
      </button>
    </> : state.status === 'loading' ? '…' :
      <button className="primary big" onClick={refresh}>{ru ? 'Повторить проверку' : 'Retry'}</button>}
  </section></main>;
}
