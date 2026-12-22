import { useEffect, useState } from 'react'
import { request } from '../api'
import { lang } from '../i18n'
import { Chip, Group, Row, ScreenHeader } from '../ui'
import { MailLoading } from '../MailLoading'
import type { Account } from '../types'
import '../notification-history.css'

type Entry = {
  id: number; accountId: number; status: string;
  subject?: string | null; sender?: string | null;
  receivedAt?: number | null; queuedAt: number; deliveredAt?: number | null;
  nextAttemptAt?: number | null; failedAttempts: number; reason?: string | null;
};

const date = (value: number) => new Date(value).toLocaleString();

export function NotificationHistoryScreen({ accounts, onBack }: { accounts: Account[]; onBack: () => void }) {
  const ru = lang === 'ru';
  const tr = (r: string, e: string) => ru ? r : e;
  const [account, setAccount] = useState('');
  const [status, setStatus] = useState('all');
  const [days, setDays] = useState('30');
  const [cursors, setCursors] = useState<number[]>([]);
  const [revision, refresh] = useState(0);
  const before = cursors[cursors.length - 1];
  const query = new URLSearchParams({ status, days });
  if (account) query.set('accountId', account);
  if (before !== undefined) query.set('before', String(before));
  const path = '/notifications/history?' + query.toString();
  const key = path + ':' + revision;
  const [result, setResult] = useState<{ key: string; entries: Entry[] | null } | null>(null);

  useEffect(() => {
    let active = true;
    void (async () => {
      try {
        const response = await request(path);
        const entries = response.ok ? await response.json() as Entry[] : null;
        if (active) setResult({ key, entries });
      } catch {
        if (active) setResult({ key, entries: null });
      }
    })();
    return () => { active = false; };
  }, [path, key]);

  const loading = result?.key !== key;
  const entries = loading ? null : result?.entries ?? null;
  const statusLabel = (value: string) => {
    switch (value) {
      case 'SENT': return tr('Отправлено', 'Sent');
      case 'PROCESSING': return tr('Отправляется', 'Sending');
      case 'RETRY': return tr('Ожидает повтора', 'Retry scheduled');
      case 'DEAD': return tr('Ошибка доставки', 'Delivery failed');
      case 'UNKNOWN': return tr('Доставка не подтверждена', 'Delivery unconfirmed');
      default: return tr('Ожидает отправки', 'Waiting to send');
    }
  };
  const reasonLabel = (value: string) => {
    switch (value) {
      case 'unconfirmed': return tr('Telegram не подтвердил отправку. Уведомление могло прийти; повтор отключён во избежание дублей.', 'Telegram did not confirm delivery. The message may have arrived; retry was disabled to avoid duplicates.');
      case 'chat_unavailable': return tr('Чат недоступен или бот заблокирован.', 'Chat unavailable or bot blocked.');
      case 'rate_limit': return tr('Ограничение частоты запросов Telegram.', 'Telegram rate limit.');
      case 'restart': return tr('Отправка прервана перезапуском сервиса.', 'Sending interrupted by a service restart.');
      case 'account_unavailable': return tr('Почтовый ящик недоступен.', 'Mailbox unavailable.');
      case 'network': return tr('Сбой соединения.', 'Connection failure.');
      case 'attempts_exhausted': return tr('Лимит попыток исчерпан.', 'Retry limit reached.');
      default: return tr('Сбой отправки уведомления.', 'Notification sending error.');
    }
  };

  return <div className="screen notification-history">
    <ScreenHeader large title={tr('История доставки', 'Delivery history')} onBack={onBack} />
    <Group>
      <div className="history-selects">
        <label>{tr('Почтовый ящик', 'Mailbox')}
          <select value={account} onChange={event => { setAccount(event.target.value); setCursors([]); }}>
            <option value="">{tr('Все ящики', 'All mailboxes')}</option>
            {accounts.map(item => <option key={item.id} value={item.id}>{item.name} · {item.email}</option>)}
          </select>
        </label>
        <label>{tr('Период добавления в очередь', 'Queued within')}
          <select value={days} onChange={event => { setDays(event.target.value); setCursors([]); }}>
            <option value="1">{tr('24 часа', '24 hours')}</option>
            <option value="7">{tr('7 дней', '7 days')}</option>
            <option value="30">{tr('30 дней', '30 days')}</option>
            <option value="90">{tr('90 дней', '90 days')}</option>
            <option value="0">{tr('Всё время', 'All time')}</option>
          </select>
        </label>
      </div>
    </Group>
    <div className="history-chips">
      {[
        ['all', tr('Все', 'All')],
        ['sent', tr('Отправлено', 'Sent')],
        ['pending', tr('В очереди', 'Queued')],
        ['failed', tr('Ошибки', 'Issues')],
      ].map(([value, label]) => <Chip key={value} selected={status === value}
        onClick={() => { setStatus(value); setCursors([]); }}>{label}</Chip>)}
    </div>
    <Group><Row accent title={tr('Обновить', 'Refresh')} onClick={() => { setCursors([]); refresh(value => value + 1); }} /></Group>
    {loading ? <MailLoading label={tr('Загрузка…', 'Loading…')} /> :
      entries === null ? <Group><Row title={tr('Не удалось загрузить историю', 'Could not load history')} /></Group> :
      entries.length === 0 ? <Group><Row title={tr('Нет уведомлений за выбранный период', 'No notifications in this period')} /></Group> :
      <div className="history-list">
        {entries.slice(0, 30).map(entry => <Group key={entry.id}>
          <div className="history-entry">
            <div className="history-entry-head">
              <strong>{accounts.find(item => item.id === entry.accountId)?.name ?? tr('Почтовый ящик', 'Mailbox')}</strong>
              <span className={'history-status history-' + entry.status.toLowerCase()}>{statusLabel(entry.status)}</span>
            </div>
            {entry.subject && <div className="history-subject">{entry.subject}</div>}
            {entry.sender && <div className="history-secondary">{entry.sender}</div>}
            <dl className="history-times">
              {entry.receivedAt != null && <><dt>{tr('Получено', 'Received')}</dt><dd>{date(entry.receivedAt)}</dd></>}
              <dt>{tr('В очереди с', 'Queued at')}</dt><dd>{date(entry.queuedAt)}</dd>
              {entry.status === 'SENT' && <><dt>{tr('Отправлено', 'Sent')}</dt><dd>{entry.deliveredAt != null ? date(entry.deliveredAt) : tr('Время не сохранено', 'Time unavailable')}</dd></>}
              {entry.nextAttemptAt != null && <><dt>{tr('Следующая попытка', 'Next attempt')}</dt><dd>{date(entry.nextAttemptAt)}</dd></>}
              {entry.failedAttempts > 0 && <><dt>{tr('Неудачных попыток', 'Failed attempts')}</dt><dd>{entry.failedAttempts}</dd></>}
            </dl>
            {entry.reason && <p className="history-reason">{reasonLabel(entry.reason)}</p>}
          </div>
        </Group>)}
      </div>}
    {(cursors.length > 0 || (entries?.length ?? 0) > 30) && <Group>
      {cursors.length > 0 && <Row accent title={tr('Предыдущая страница', 'Previous page')} onClick={() => setCursors(stack => stack.slice(0, -1))} />}
      {entries && entries.length > 30 && <Row accent title={tr('Следующая страница', 'Next page')} onClick={() => setCursors(stack => [...stack, entries[29].id])} />}
    </Group>}
    <p className="history-note">{tr('Отправлено означает, что Telegram подтвердил приём уведомления, а не его прочтение. Письма, исключённые фильтрами до добавления в очередь, не отображаются.', 'Sent means Telegram accepted the notification, not that it was read. Emails excluded by filters before queuing do not appear.')}</p>
  </div>;
}
