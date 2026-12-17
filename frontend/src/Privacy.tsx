import { useEffect, useState, useSyncExternalStore, type ReactNode } from 'react'
import { lang, t } from './i18n'
import { Group, Row, SwitchRow } from './ui'
import { action, delays, deviceType, discard, lock, permissions, setDelay, snapshot, subscribe } from './privacyLock'
import './privacy.css'

const ru = lang === 'ru';
const reason = ru ? 'Подтвердите доступ к почте в FromMailBot' : 'Confirm access to your mail in FromMailBot';
const message = {
  failed: ru ? 'Подтвердить личность не удалось. Попробуйте ещё раз.' : 'Authentication failed. Try again.',
  storage: ru ? 'Не удалось сохранить настройки.' : 'Could not save your settings.',
  invalid: ru ? 'Проверьте код восстановления.' : 'Check your recovery code.',
};
const settingsLabel = ru ? 'Разрешить доступ в Telegram' : 'Manage access in Telegram';
function usePrivacy() { return useSyncExternalStore(subscribe, snapshot); }

function Password({ setup, submit, busy }: { setup: boolean; submit: (value: string) => void; busy: boolean }) {
  const [value, setValue] = useState('');
  const [repeat, setRepeat] = useState('');
  const label = setup ? (ru ? 'Пароль от 10 символов' : 'Password, 10+ characters') : (ru ? 'Пароль' : 'Password');
  return <form className="privacy-code" style={{ display: 'grid', gap: 10, width: '100%' }}
    onSubmit={e => { e.preventDefault(); if (!busy) submit(value); }}>
    <input required type="password" autoComplete="off" maxLength={128} placeholder={label} aria-label={label}
      value={value} onChange={e => setValue(e.target.value)} />
    {setup && <input required type="password" autoComplete="off" maxLength={128}
      placeholder={ru ? 'Повторите пароль' : 'Repeat password'} value={repeat} onChange={e => setRepeat(e.target.value)} />}
    <button className="primary big" disabled={busy || !value || (setup && (value.length < 10 || value !== repeat))}>
      {setup ? (ru ? 'Создать пароль' : 'Create password') : (ru ? 'Подтвердить' : 'Confirm')}
    </button>
  </form>;
}

export function PrivacySettings() {
  const { config, busy, pending, ready, error, settings } = usePrivacy();
  useEffect(() => () => discard(), []);
  const [changing, setChanging] = useState(false);
  const type = deviceType();
  const label = type === 'face' ? (ru ? 'Вход по лицу' : 'Face recognition')
    : type === 'finger' ? (ru ? 'Вход по отпечатку' : 'Fingerprint')
    : (ru ? 'Вход по биометрии' : 'Biometric unlock');
  return (
    <Group title={ru ? 'Конфиденциальность' : 'Privacy'}
      footer={ru ? 'Блокировка действует в этом браузере Telegram. Сообщения в чате остаются видимыми.'
        : 'Locks this Telegram browser only. Chat messages remain visible.'}>
      {!config?.salt && (ready || config) ? <SwitchRow title={label} checked={!!config} disabled={busy || !ready || !!pending}
        subtitle={!ready ? (ru ? 'Недоступно в этом клиенте или на устройстве' : 'Unavailable on this client or device') : undefined}
        onChange={enabled => void action(enabled ? 'enable' : 'disable', reason)} /> : <>
        <Row accent title={config ? (ru ? 'Отключить пароль' : 'Disable password') : (ru ? 'Вход по паролю' : 'Password lock')}
          subtitle={ru ? 'Локальная защита на этом устройстве' : 'Local protection on this device'}
          onClick={busy || pending ? undefined : () => setChanging(!changing)} />
        {changing && !pending && <Password key={String(!!config)} setup={!config} busy={busy}
          submit={value => { setChanging(false); void action(config ? 'disable' : 'password', reason, value); }} />}
      </>}
      {settings && <Row title={settingsLabel} accent onClick={permissions} />}
      {pending && <>
        <Row title={ru ? 'Сохраните код в менеджере паролей' : 'Save this code in your password manager'}
          subtitle={ru ? 'Код позволит отключить блокировку, если вы потеряете доступ. Показываем его один раз.'
            : 'This code disables the lock if you lose access. It is shown only once.'} />
        <div className="privacy-code"><code>{pending.match(/.{4}/g)?.join('-')}</code></div>
        <Row accent title={ru ? 'Код сохранён, включить блокировку' : 'Code saved, enable lock'}
          onClick={busy ? undefined : () => void action('confirm', reason)} />
        <Row title={t.cancel} onClick={discard} />
      </>}
      {config && <>
        <Row title={ru ? 'После сворачивания' : 'When minimized'}>
          <select className="privacy-time" disabled={busy} value={config.minutes}
            aria-label={ru ? 'Автоблокировка' : 'Auto-lock'} onChange={e => setDelay(Number(e.target.value))}>
            {delays.map(n => <option key={n} value={n}>{n ? n + (ru ? ' мин' : ' min') : (ru ? 'Сразу' : 'Immediately')}</option>)}
          </select>
        </Row>
        <Row accent title={ru ? 'Заблокировать сейчас' : 'Lock now'} onClick={lock} />
      </>}
      {error && <Row danger title={message[error]} />}
    </Group>
  );
}

function Locked() {
  const { ready, busy, error, settings, config } = usePrivacy();
  const [reset, setReset] = useState(false);
  const [code, setCode] = useState('');
  return (
    <main className="privacy-gate">
      <section>
        <svg width="48" height="48" viewBox="0 0 48 48" fill="none" stroke="currentColor" strokeWidth="3" aria-hidden="true">
          <rect x="9" y="20" width="30" height="23" rx="6" /><path d="M15 20v-6a9 9 0 0 1 18 0v6M24 29v5" strokeLinecap="round" />
        </svg>
        <h1>{ru ? 'Почта заблокирована' : 'Mail locked'}</h1>
        {reset ? <>
          <p>{ru ? 'Введите код FromMailBot, чтобы отключить блокировку на этом устройстве.' : 'Enter your FromMailBot code to disable the lock on this device.'}</p>
          <input type="password" autoComplete="off" maxLength={64} value={code}
            aria-label={ru ? 'Код восстановления' : 'Recovery code'} onChange={e => setCode(e.target.value)} />
          <button className="primary big" disabled={busy || !code} onClick={() => void action('recover', reason, code)}>
            {ru ? 'Отключить блокировку' : 'Disable lock'}
          </button>
        </> : config?.salt ? <Password setup={false} busy={busy} submit={v => void action('unlock', reason, v)} /> : <>
          <button className="primary big" disabled={busy || !ready} onClick={() => void action('unlock', reason)}>
            {busy ? '…' : (ru ? 'Разблокировать' : 'Unlock')}
          </button>
          {settings && <button className="link-button" onClick={permissions}>{settingsLabel}</button>}
        </>}
        {error && <p role="alert">{message[error]}</p>}
        <button className="link-button" disabled={busy} onClick={() => { setCode(''); setReset(!reset); }}>
          {reset ? t.cancel : (ru ? 'Войти по коду восстановления' : 'Use recovery code')}
        </button>
      </section>
    </main>
  );
}

export function PrivacyGate({ children }: { children: ReactNode }) {
  const { locked, checking, blocked } = usePrivacy();
  if (checking) return <main className="privacy-gate">…</main>;
  if (blocked) return <main className="privacy-gate"><section>
    <p>{ru ? 'Не удалось прочитать настройки защиты.' : 'Cannot read privacy settings.'}</p>
    <button className="primary big" onClick={() => window.location.reload()}>{ru ? 'Повторить' : 'Retry'}</button>
  </section></main>;
  return locked ? <Locked /> : children;
}
