import { useEffect, useState } from 'react'
import { lang, t } from '../i18n'
import { CUSTOM_PROVIDER_ID, CUSTOM_STEPS, PROVIDERS, findProvider, providerHint, providerSteps, providerTitle, stepKey, stepUrl } from '../providers'
import { openLink } from '../telegram'
import { normalizeImapHost } from '../mailboxSetup'
import { Chip, Icon, ScreenHeader, SetupProgress } from '../ui'

export interface PasswordForm {
  email: string;
  host: string;
  password: string;
  name: string;
}

interface Props {
  email: string;
  initialProviderId: string;
  forwardingEnabled: boolean;
  busy: boolean;
  onBack: () => void;
  onSubmit: (form: PasswordForm) => void;
  onSwitchToForward: () => void;
}

// Шаг 2 для пароля приложения: инструкция для выбранной почты и поле пароля
export function AddPassword({ email, initialProviderId, forwardingEnabled, busy, onBack, onSubmit, onSwitchToForward }: Props) {
  const [providerId, setProviderId] = useState(initialProviderId || CUSTOM_PROVIDER_ID);
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const changeProvider = (id: string) => {
    if (busy || id === providerId) return;
    setProviderId(id);
    setPassword('');
    setShowPassword(false);
  };
  const [name, setName] = useState('');
  const [customHost, setCustomHost] = useState('');

  const provider = findProvider(providerId);
  const custom = !provider;
  const steps = provider ? providerSteps(provider) : CUSTOM_STEPS;
  const host = provider ? provider.host : customHost.trim();
  const normalizedHost = normalizeImapHost(host);
  const ready = password.trim().length > 0 && normalizedHost !== null;

  useEffect(() => {
    const hide = () => { if (document.hidden) setShowPassword(false); };
    document.addEventListener('visibilitychange', hide);
    return () => document.removeEventListener('visibilitychange', hide);
  }, []);

  const submit = (event: React.FormEvent) => {
    event.preventDefault();
    if (!ready || busy || !normalizedHost) return;
    onSubmit({ email, host: normalizedHost, password: password.trim(), name: name.trim() });
  };

  return (
    <form className="screen" onSubmit={submit}>
      <ScreenHeader title={t.appPasswordLabel} subtitle={t.step2(email)} onBack={onBack} />
      <SetupProgress step={2} />
      <p className="field-hint">{t.appPasswordScreenLede}</p>

      <div className="chips-row">
        {PROVIDERS.map((item) => (
          <Chip key={item.id} selected={providerId === item.id} onClick={() => changeProvider(item.id)}>{providerTitle(item)}</Chip>
        ))}
        <Chip selected={custom} onClick={() => changeProvider(CUSTOM_PROVIDER_ID)}>{t.otherProvider}</Chip>
      </div>

      <ol className="steps-card">
        {steps.map((step, index) => (
          <li key={stepKey(step)}>
            <span className="step-num">{index + 1}</span>
            <span className="step-body">
              {typeof step === 'string' ? step : (
                <>
                  {step.text}
                  <button type="button" className="tinted small step-button" onClick={() => openLink(stepUrl(step, email))}>
                    {step.button} <Icon name="external" size={14} />
                  </button>
                </>
              )}
            </span>
          </li>
        ))}
      </ol>

      <section className="group">
        {custom && (
          <>
            <label htmlFor="imap-host" className="group-title">{t.imapServer}</label>
            <div className="input-box">
              <input id="imap-host" placeholder="imap.example.com" autoCapitalize="none" disabled={busy} autoCorrect="off" spellCheck={false} value={customHost} onChange={(e) => { setCustomHost(e.target.value); setPassword(''); setShowPassword(false); }} />
            </div>
            <p className="group-footer">{lang === 'ru' ? 'Имя IMAP-сервера без https:// и порта. SSL, порт 993.' : 'IMAP hostname without https:// or a port. SSL, port 993.'}</p>
          </>
        )}
        <label htmlFor="app-password" className="group-title">{t.appPasswordLabel}</label>
        <div className="input-box">
          <input
            id="app-password"
            type={showPassword ? "text" : "password"}
            disabled={busy}
            spellCheck={false}
            autoCapitalize="none"
            autoComplete="new-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
          <button type="button" className="text-button password-visibility" disabled={busy} aria-pressed={showPassword} onClick={() => setShowPassword(value => !value)}>{showPassword ? (lang === 'ru' ? 'Скрыть' : 'Hide') : (lang === 'ru' ? 'Показать' : 'Show')}</button>
        </div>
        {provider && <p className="group-footer">{providerHint(provider)}</p>}

        <label htmlFor="mailbox-name" className="group-title">{t.nameLabel} <span className="optional">{t.optional}</span></label>
        <div className="input-box">
          <input id="mailbox-name" disabled={busy} placeholder={t.namePlaceholder} value={name} onChange={(e) => setName(e.target.value)} />
        </div>
      </section>

      <div className="bottom-actions sticky">
        <button type="submit" className="primary big" disabled={!ready || busy}>
          {busy ? t.checkingShort : t.connect}
        </button>
        {forwardingEnabled && (
          <button type="button" className="text-button" disabled={busy} onClick={onSwitchToForward}>{t.cantConnect}</button>
        )}
      </div>
    </form>
  );
}
