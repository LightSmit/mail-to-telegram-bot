import '../personalization.css'
import { feedbackEnabled, hasFeedback, saveFeedback } from '../feedback'
import { PrivacySettings } from '../Privacy'
import { PresentationSettings } from './PresentationSettings'
import { openTelegramLink } from '../telegram'
import { useEffect, useState } from 'react'
import { lang, rememberLang, t, type Lang } from '../i18n'
import type { NotificationSettings } from '../NotificationsSection'
import { Group, Icon, Row, ScreenHeader, Switch, SwitchRow } from '../ui'

// Варианты сводки в том же порядке, что и t.digestOptions
const DIGEST_HOURS = [0, 1, 3, 6, 12, 24];

const ru = lang === 'ru';
const privacyModes = [
  ['FULL', ru ? 'Полное' : 'Full', ru ? 'Тема, адреса, кнопки и доступные коды' : 'Subject, addresses, actions and available codes'],
  ['COMPACT', ru ? 'Сокращённое' : 'Compact', ru ? 'Имена отправителя и ящика, если доступны, и дата' : 'Sender and mailbox names when available, plus date'],
  ['PRIVATE', ru ? 'Конфиденциальное' : 'Private', ru ? 'Только факт получения и дата' : 'Only a new mail alert and date'],
] as const;

function browserTimezone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'Europe/Moscow';
  } catch {
    return 'Europe/Moscow';
  }
}

interface Props {
  load: () => Promise<NotificationSettings | null>;
  save: (settings: NotificationSettings) => Promise<NotificationSettings | null>;
  saveLanguage: (value: Lang) => Promise<boolean>;
  sky: boolean;
  onSky: (enabled: boolean) => void;
  onDeleteAll: () => Promise<boolean>;
  onSupport: () => void;
  onNotificationHistory: () => void;
}

export function SettingsScreen({ load, save, saveLanguage, sky, onSky, onDeleteAll, onSupport, onNotificationHistory }: Props) {
  const [settings, setSettings] = useState<NotificationSettings | null>(null);
  const supportBot = settings?.supportBot;
  const newsChannel = settings?.newsChannel;
  const [haptics, setHaptics] = useState(feedbackEnabled);
  const [dirty, setDirty] = useState(false);
  const [privacyDirty, setPrivacyDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [deleting, setDeleting] = useState(false);

  useEffect(() => {
    load().then((loaded) => loaded && setSettings(loaded));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const update = (patch: Partial<NotificationSettings>) => {
    if (!settings || saving) return;
    setSettings({ ...settings, ...patch });
    setDirty(true);
    if (patch.cardPrivacy) setPrivacyDirty(true);
  };

  const submit = async () => {
    if (!settings) return;
    setSaving(true);
    // Часовой пояс берем из телефона при каждом сохранении: переехал - время сводки сдвинется само
    const saved = await save({ ...settings, timezone: browserTimezone() });
    setSaving(false);
    if (saved) {
      setSettings(saved);
      setDirty(false);
      setPrivacyDirty(false);
    }
  };

  const chooseLang = async (value: Lang) => {
    if (value === lang) return;
    if (await saveLanguage(value) && rememberLang(value)) window.location.reload();
  };

  const deleteAll = async () => {
    setDeleting(true);
    await onDeleteAll();
    setDeleting(false);
    setConfirmDelete(false);
  };

  return (
    <div className="screen settings-screen">
      <ScreenHeader large title={t.tabSettings} />

      <section className="personalization-section" aria-labelledby="personalization-heading">
        <h2 id="personalization-heading" className="personalization-heading">{ru ? 'Персонализация' : 'Personalization'}</h2>
      <Group icon="globe" title={ru ? 'Язык и взаимодействие' : 'Language and interaction'} className="personalization-group">
        <Row icon="globe" iconBg="#2F6FB5" title={t.languageLabel}>
          <div className="mini-segmented" role="group" aria-label={t.languageLabel}>
            {(['ru', 'en'] as const).map((value) => (
              <button key={value} type="button" aria-pressed={lang === value} onClick={() => chooseLang(value)}>
                {value.toUpperCase()}
              </button>
            ))}
          </div>
        </Row>
        {hasFeedback && (
          <Row icon="pulse" iconBg="#257A94" title={t.hapticLabel}>
            <span className="feedback-setting">
              <Switch checked={haptics} label={t.hapticLabel} onChange={value => {
                saveFeedback(value);
                setHaptics(value);
              }} />
            </span>
          </Row>
        )}
      </Group>

      <Group icon="sparkle" title={ru ? 'Оформление' : 'Appearance'} className="personalization-group">
        <div className="personalization-options" role="group" aria-label={t.animatedBg}>
          {([false, true] as const).map(value => (
            <button key={String(value)} type="button" className="personalization-option" aria-pressed={sky === value} onClick={() => onSky(value)}>
              <span className={value ? "personalization-sample stars" : "personalization-sample"} aria-hidden="true">
                {value && <span className="personalization-preview-sky">{Array.from({ length: 9 }, (_, index) => <i key={index} />)}</span>}
                <span className="personalization-preview-title">{ru ? 'Моя почта' : 'My mail'}</span>
                <span className="personalization-preview-mail"><span className="personalization-preview-avatar"><Icon name="globe" size={12} /></span><span><b>{ru ? 'Входящие' : 'Inbox'}</b><small>{ru ? 'Новое письмо' : 'New message'}</small></span></span>
                <span className="personalization-preview-nav"><Icon name="globe" size={12} /><Icon name="sparkle" size={12} /><Icon name="lock" size={12} /></span>
              </span>
              <span className="personalization-option-label">{value ? (ru ? 'Анимированный' : 'Animated') : (ru ? 'Статичный' : 'Static')}{sky === value && <Icon name="check" size={16} />}</span>
            </button>
          ))}
        </div>
        <p className="personalization-preview-hint">{t.animatedBgHint}</p>
      </Group>

        <PresentationSettings />
      </section>

      <PrivacySettings />

      {settings && (
        <>
          {settings.cardPrivacy && (
            <Group icon="lock" title={ru ? 'Содержимое уведомлений' : 'Notification content'}
              footer={ru
                ? 'Для новых писем во всех ящиках, включая группы. Старые сообщения останутся в чате. В двух скрытых режимах письмо открывается только владельцем в приложении. Предупреждения о фишинге остаются.'
                : 'Applies to new mail across all mailboxes, including groups. Existing messages remain visible. In Compact and Private, only the owner can open mail in the app. Phishing warnings stay on.'}>
              {privacyModes.map(([value, name, hint]) => (
                <Row key={value} title={name} subtitle={hint} onClick={saving ? undefined : () => update({ cardPrivacy: value })}>
                  {settings.cardPrivacy === value && <span className="row-check"><Icon name="check" size={18} /></span>}
                </Row>
              ))}
              {privacyDirty && (
                <Row accent title={saving ? t.saving : t.save} onClick={saving ? undefined : submit} />
              )}
            </Group>
          )}

          <Group icon="bell" title={t.howToSend} footer={settings.digestHours > 0 ? t.digestOnHint : t.digestOffHint}>
            {DIGEST_HOURS.map((hours, index) => (
              <Row key={hours} title={t.digestOptions[index]} onClick={() => update({ digestHours: hours })}>
                {settings.digestHours === hours && <span className="row-check"><Icon name="check" size={18} /></span>}
              </Row>
            ))}
          </Group>

          <Group icon="moon" title={t.quietHours} footer={`${t.quietHint} ${t.timezone(browserTimezone())}`}>
            <SwitchRow title={t.quietHours} checked={settings.quietEnabled} onChange={(quietEnabled) => update({ quietEnabled })} />
            {settings.quietEnabled && (
              <>
                <Row title={t.from}>
                  <input className="time-input" type="time" aria-label={t.from} value={settings.quietStart} onChange={(e) => update({ quietStart: e.target.value })} />
                </Row>
                <Row title={t.to}>
                  <input className="time-input" type="time" aria-label={t.to} value={settings.quietEnd} onChange={(e) => update({ quietEnd: e.target.value })} />
                </Row>
              </>
            )}
          </Group>

          {dirty && !privacyDirty && (
            <button type="button" className="primary big" disabled={saving} onClick={submit}>
              {saving ? t.saving : t.save}
            </button>
          )}
        </>
      )}

      <Group>
        <Row icon="bell" iconBg="#2F6FB5" title={lang === 'ru' ? 'История доставки' : 'Delivery history'}
          subtitle={lang === 'ru' ? 'Отправленные уведомления и ошибки' : 'Sent notifications and delivery issues'}
          onClick={onNotificationHistory} />
      </Group>


      {newsChannel && /^https:\/\/t\.me\/[A-Za-z0-9_]{5,32}$/.test(newsChannel) && (
        <Group>
          <Row icon="send" iconBg="#2F6FB5" title={lang === 'ru' ? 'Новости и обновления' : 'News and updates'}
            subtitle={lang === 'ru' ? 'Канал Mail to Telegram' : 'Mail to Telegram channel'}
            onClick={() => openTelegramLink(newsChannel)} />
        </Group>
      )}

      <Group icon="send" title={lang === 'ru' ? 'Поддержка' : 'Support'}>
        <Row accent title={lang === 'ru' ? 'Мои обращения' : 'My tickets'} onClick={onSupport} />
        {supportBot && /^[a-zA-Z0-9_]{5,32}$/.test(supportBot) ? (
          <Row accent title={lang === 'ru' ? 'Написать в чате' : 'Contact support in chat'}
            subtitle={lang === 'ru' ? 'Ответ придёт в чат с ботом' : 'Replies arrive in the bot chat'}
            onClick={() => openTelegramLink(`https://t.me/${supportBot}?start=support`)} />
        ) : (
          <Row title={lang === 'ru' ? 'Отправьте /support в чат с ботом' : 'Send /support in the bot chat'} />
        )}
      </Group>

      <Group icon="trash" title={t.myData} footer={confirmDelete ? t.deleteWarning : t.myDataHint}>
        {confirmDelete ? (
          <>
            <Row title={deleting ? t.deleting : t.deleteConfirm} danger onClick={deleting ? undefined : deleteAll} />
            <Row title={t.cancel} accent onClick={() => setConfirmDelete(false)} />
          </>
        ) : (
          <Row icon="trash" iconBg="#8E2F2A" title={t.deleteAll} danger onClick={() => setConfirmDelete(true)} />
        )}
      </Group>
    </div>
  );
}
