import { useState } from 'react'
import { lang, t } from '../i18n'
import { CUSTOM_PROVIDER_ID, PROVIDERS, detectProvider, findProvider, forwardSteps, providerTitle, stepKey, stepUrl } from '../providers'
import { openLink } from '../telegram'
import type { Account } from '../types'
import { Chip, Icon, ScreenHeader, SetupProgress, StatusLine } from '../ui'

interface Props {
  account: Account;
  onBack: () => void;
  onDone: () => void;
  onRefresh: () => Promise<void>;
}

// Шаг 2 для режима без пароля: адрес для пересылки и инструкция для выбранной почты
export function ForwardSetup({ account, onBack, onDone, onRefresh }: Props) {
  const [copied, setCopied] = useState(false);
  const [copyFailed, setCopyFailed] = useState(false);
  const [refreshing, setRefreshing] = useState(false);
  const [providerId, setProviderId] = useState(detectProvider(account.email)?.id ?? CUSTOM_PROVIDER_ID);
  const address = account.forwardAddress ?? '';
  const provider = findProvider(providerId);
  const steps = forwardSteps(provider);

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(address);
      setCopyFailed(false);
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    } catch {
      setCopyFailed(true);
    }
  };

  return (
    <div className="screen">
      <ScreenHeader
        title={account.forwardReceived ? t.forwardAddressTitle : t.enableForwardTitle}
        subtitle={account.forwardReceived ? account.email : t.step2(account.email)}
        onBack={onBack}
      />

      {!account.forwardReceived && <SetupProgress step={2} />}
      <div className="address-card">
        <span className="address-text">
          <span className="address-label">{t.yourForwardAddress}</span>
          <code className="address-value">{address}</code>
        </span>
        <button type="button" className="tinted small" onClick={copy}>
          <Icon name={copied ? 'check' : 'copy'} size={16} /> {copied ? t.copiedShort : t.copy}
        </button>
      </div>

      {copyFailed && <p role="status" className="group-footer">{lang === 'ru' ? 'Не удалось скопировать. Выделите адрес вручную.' : 'Could not copy. Select the address manually.'}</p>}
      <StatusLine tone={account.forwardReceived ? 'ok' : 'warn'}>
        {account.forwardReceived ? t.forwardWorking : t.forwardStatus}
      </StatusLine>

      {!account.forwardReceived && <button type="button" className="tinted" disabled={refreshing} onClick={async () => {
        setRefreshing(true);
        try { await onRefresh(); } finally { setRefreshing(false); }
      }}>{refreshing ? (lang === 'ru' ? 'Проверяем…' : 'Checking…') : (lang === 'ru' ? 'Проверить статус пересылки' : 'Check forwarding status')}</button>}

      <div className="chips-row">
        {PROVIDERS.filter((item) => item.forwardSteps).map((item) => (
          <Chip key={item.id} selected={providerId === item.id} onClick={() => setProviderId(item.id)}>{providerTitle(item)}</Chip>
        ))}
        <Chip selected={!provider?.forwardSteps} onClick={() => setProviderId(CUSTOM_PROVIDER_ID)}>{t.otherProvider}</Chip>
      </div>

      <ol className="steps-card">
        {steps.map((step, index) => (
          <li key={stepKey(step)}>
            <span className="step-num">{index + 1}</span>
            <span className="step-body">
              {typeof step === 'string' ? step : (
                <>
                  {step.text}
                  <button type="button" className="tinted small step-button" onClick={() => openLink(stepUrl(step, account.email))}>
                    {step.button} <Icon name="external" size={14} />
                  </button>
                </>
              )}
            </span>
          </li>
        ))}
      </ol>

      <p className="group-footer">{t.forwardLimits}</p>
      {!account.forwardReceived && <p className="group-footer">{t.forwardAutoNote}</p>}

      <div className="bottom-actions sticky">
        <button type="button" className="primary big" onClick={onDone}>{t.done}</button>
      </div>
    </div>
  );
}
