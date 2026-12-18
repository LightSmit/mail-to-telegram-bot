import { useEffect, useState, useSyncExternalStore, type ReactNode } from 'react'
import { lang, t } from './i18n'
import { Group, Row, SwitchRow } from './ui'
import { action, delays, deviceType, discard, lock, permissions, setDelay, snapshot, subscribe, validSecret, type Mode } from './privacyLock'
import { AccountGate, AccountSettings } from './AccountGate'
import { ChoiceMenu } from './ChoiceMenu'
import { PinEntry } from './PinEntry'
import { LockArt } from './LockArt'
import './privacy.css'

const ru = lang === 'ru';
const reason = ru ? 'Подтвердите доступ к почте в FromMailBot' : 'Confirm access to your mail in FromMailBot';
const message = {
  network: ru ? 'Проверка недоступна. Проверьте соединение и заново откройте приложение.' : 'Verification unavailable. Check your connection and reopen the app.',
  limited: ru ? 'Лимит попыток. Повторите через ' : 'Too many attempts. Retry in ',
  failed: ru ? 'Подтвердить личность не удалось. Попробуйте ещё раз.' : 'Authentication failed. Try again.',
  storage: ru ? 'Не удалось сохранить настройки.' : 'Could not save your settings.',
  invalid: ru ? 'Проверьте код восстановления.' : 'Check your recovery code.',
};
const settingsLabel = ru ? 'Разрешить доступ в Telegram' : 'Manage access in Telegram';
function usePrivacy() { return useSyncExternalStore(subscribe, snapshot); }

function Problem() {
  const { error, wait } = usePrivacy();
  if (!error) return null;
  return <p role="alert" className="privacy-code">{message[error]}{error === 'limited' && (wait + (ru ? ' с.' : 's.'))}</p>;
}

const labels = {
  pin4: ru ? 'PIN · 4 цифры' : 'PIN · 4 digits',
  pin6: ru ? 'PIN · 6 цифр' : 'PIN · 6 digits',
  password: ru ? 'Пароль · 8–16 символов' : 'Password · 8–16 characters',
};

function Password({ purpose }: { purpose: 'password' | 'unlock' | 'change' | 'disable' }) {
  const { busy, config, error } = usePrivacy();
  const setup = purpose === 'password';
  const [choice, setChoice] = useState<Mode>('pin6');
  const mode = setup ? choice : config?.mode;
  const [value, setValue] = useState('');
  const [repeat, setRepeat] = useState('');
  const pin = mode === 'pin4' || mode === 'pin6';
  const label = mode ? labels[mode] : (ru ? 'Текущий пароль' : 'Current password');
  const valid = mode ? validSecret(mode, value) : !!value;
  const props = { type: 'password', autoComplete: 'off', disabled: busy,
    inputMode: pin ? 'numeric' as const : 'text' as const, maxLength: mode ? 32 : 128 };
  const again = ru ? 'Повторите ввод' : 'Repeat to confirm';
  if (purpose === 'unlock' && (mode === 'pin4' || mode === 'pin6')) {
    return <PinEntry key={mode} mode={mode} busy={busy} failed={error === 'failed'} label={label} reason={reason} />;
  }
  return <form className="lock-form" onSubmit={e => {
    e.preventDefault();
    if (busy || !valid || (setup && value !== repeat)) return;
    void action(purpose, reason, value, choice);
    setValue(''); setRepeat('');
  }}>
    {setup && <ChoiceMenu<Mode> label={ru ? 'Способ входа' : 'Unlock method'} value={choice} disabled={busy}
      onChange={next => { setChoice(next); setValue(''); setRepeat(''); }}
      options={[{ value: 'pin6', label: labels.pin6 }, { value: 'pin4', label: labels.pin4 },
        { value: 'password', label: labels.password }]} />}
    {setup && <small>{ru ? 'Для проверки нужен интернет. Не используйте пароль от почты.' : 'Requires internet. Do not reuse your email password.'}</small>}
    <input {...props} required placeholder={label} aria-label={label} value={value}
      onChange={e => setValue(e.target.value)} />
    {setup && <input {...props} required placeholder={again} aria-label={again} value={repeat}
      onChange={e => setRepeat(e.target.value)} />}
    {value && !valid && <small>{label}</small>}
    {setup && repeat && value !== repeat && <small>{ru ? 'Значения не совпадают' : 'Values do not match'}</small>}
    <button className="primary big" disabled={busy || !valid || (setup && value !== repeat)}>
      {busy ? '…' : setup ? (ru ? 'Далее' : 'Continue') : (ru ? 'Подтвердить' : 'Confirm')}
    </button>
  </form>;
}

function BackupCode() {
  const { busy, pending } = usePrivacy();
  const [saved, setSaved] = useState(false);
  const [suffix, setSuffix] = useState('');
  const hint = ru ? 'Последние 8 знаков кода без дефиса' : 'Last 8 characters without the hyphen';
  return <div className="lock-form">
    {!saved ? <>
      <strong>{ru ? 'Сохраните код восстановления' : 'Save your recovery code'}</strong>
      <small>{ru ? 'Запишите код отдельно от Telegram. Не отправляйте его боту или поддержке. При сворачивании настройка отменится.' :
        'Keep this code outside Telegram. Never send it to the bot or support. Minimizing cancels setup.'}</small>
      <code>{pending.match(/.{4}/g)?.join('-')}</code>
      <button className="primary big" onClick={() => setSaved(true)}>{ru ? 'Я сохранил код' : 'I saved the code'}</button>
    </> : <>
      <small>{hint}</small>
      <input type="password" autoComplete="off" maxLength={9} aria-label={hint} value={suffix}
        onChange={e => setSuffix(e.target.value.replace('-', ''))} />
      <button className="primary big" disabled={busy || suffix.length !== 8}
        onClick={() => void action('confirm', reason, suffix)}>{ru ? 'Подтвердить и сохранить' : 'Confirm and save'}</button>
      <button className="link-button" disabled={busy} onClick={() => { setSuffix(''); setSaved(false); }}>
        {ru ? 'Посмотреть код снова' : 'View code again'}
      </button>
    </>}
    <button disabled={busy} className="link-button" onClick={discard}>{t.cancel}</button>
  </div>;
}

function Replacement() {
  const { pending } = usePrivacy();
  return pending ? <BackupCode /> : <>
    <p className="privacy-code">{ru ? 'Задайте новый PIN или пароль за 3 минуты. Прежняя защита и код заменятся после подтверждения.' :
      'Set a new PIN or password within 3 minutes. Your old lock and code remain valid until confirmation.'}</p>
    <Password purpose="password" />
    <button className="link-button" onClick={discard}>{t.cancel}</button>
  </>;
}

export function PrivacySettings() {
  const { config } = usePrivacy();
  return <><SettingsPanel key={config?.digest ?? 'off'} /><AccountSettings /></>;
}

function SettingsPanel() {
  const { config, busy, pending, ready, replacing, settings } = usePrivacy();
  useEffect(() => () => discard(), []);
  const [form, setForm] = useState<'password' | 'change' | 'disable' | null>(null);
  const type = deviceType();
  const label = type === 'face' ? (ru ? 'Вход по лицу' : 'Face recognition')
    : type === 'finger' ? (ru ? 'Вход по отпечатку' : 'Fingerprint')
    : (ru ? 'Вход по биометрии' : 'Biometric unlock');
  return (
    <Group icon="lock" title={ru ? 'Конфиденциальность' : 'Privacy'}
      footer={ru ? 'Блокировка действует в этом браузере Telegram. Сообщения в чате остаются видимыми.'
        : 'Locks this Telegram browser only. Chat messages remain visible.'}>
      {replacing ? <Replacement /> : pending ? <BackupCode /> : <>
        {!config?.salt && (ready || config) && <SwitchRow title={label} checked={!!config}
          disabled={busy || !ready} onChange={enabled => void action(enabled ? 'enable' : 'disable', reason)} />}
        {settings && !config?.salt && <Row title={settingsLabel} accent onClick={permissions} />}
        {!config && <Row accent title={ru ? 'Вход по PIN или паролю' : 'Use PIN or password'}
          onClick={busy ? undefined : () => setForm(form === 'password' ? null : 'password')} />}
        {config?.salt && <>
          <Row accent title={ru ? 'Сменить PIN или пароль' : 'Change PIN or password'}
            subtitle={ru ? 'Также обновит код восстановления' : 'Also replaces the recovery code'}
            onClick={busy ? undefined : () => setForm(form === 'change' ? null : 'change')} />
          <Row danger title={ru ? 'Отключить блокировку' : 'Disable lock'}
            onClick={busy ? undefined : () => setForm(form === 'disable' ? null : 'disable')} />
        </>}
        {form && (form === 'password' ? !config : !!config?.salt) && <>
          <p className="privacy-code">{form === 'disable' ? (ru ? 'Подтвердите отключение защиты' : 'Confirm disabling the lock')
            : form === 'change' ? (ru ? 'Подтвердите текущий PIN или пароль' : 'Enter current PIN or password') : null}</p>
          <Password key={form} purpose={form} />
        </>}
      </>}
      {config && !replacing && <>
        <Row title={ru ? 'После сворачивания' : 'When minimized'}>
          <ChoiceMenu<number> className="privacy-time" disabled={busy} value={config.minutes}
            label={ru ? 'Автоблокировка' : 'Auto-lock'} onChange={n => void setDelay(n)}
            options={delays.map(n => ({ value: n, label: n ? n + (ru ? ' мин' : ' min') : (ru ? 'Сразу' : 'Immediately') }))} />
        </Row>
        <Row accent title={ru ? 'Заблокировать сейчас' : 'Lock now'} onClick={lock} />
      </>}
      <Problem />
    </Group>
  );
}

function Locked() {
  const { ready, busy, replacing, settings, config } = usePrivacy();
  const [reset, setReset] = useState(false);
  const [code, setCode] = useState('');
  return (
    <main className="privacy-gate">
      <section>
        <LockArt />
        <h1>{ru ? 'Почта заблокирована' : 'Mail locked'}</h1>
        {replacing ? <Replacement /> : reset ? <>
          <p>{ru ? 'Введите сохранённый код восстановления, чтобы задать новый PIN или пароль.' : 'Enter your saved recovery code to set a new PIN or password.'}</p>
          <input type="password" autoComplete="off" maxLength={64} value={code}
            aria-label={ru ? 'Код восстановления' : 'Recovery code'} onChange={e => setCode(e.target.value)} />
          <button className="primary big" disabled={busy || !code} onClick={() => { void action('recover', reason, code); setCode(''); }}>
            {ru ? 'Проверить код' : 'Verify code'}
          </button>
        </> : config?.salt ? <Password purpose="unlock" /> : <>
          <button className="primary big" disabled={busy || !ready} onClick={() => void action('unlock', reason)}>
            {busy ? '…' : (ru ? 'Разблокировать' : 'Unlock')}
          </button>
          {settings && <button className="link-button" onClick={permissions}>{settingsLabel}</button>}
        </>}
        <Problem />
        {!replacing && <button className="link-button" disabled={busy} onClick={() => { setCode(''); setReset(!reset); }}>
          {reset ? t.cancel : (ru ? 'Восстановить доступ' : 'Use recovery code')}
        </button>}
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
  return locked ? <Locked /> : <AccountGate>{children}</AccountGate>;
}
