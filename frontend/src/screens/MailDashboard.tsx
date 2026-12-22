import { useEffect, useState } from 'react'
import { request } from '../api'
import { lang, t } from '../i18n'
import { MailLoading } from '../MailLoading'
import { displayName, statusLabel, statusTone, type Account } from '../types'
import { Avatar, Chip, Group, Icon, Row, StatusLine } from '../ui'
import '../mail-dashboard.css'

export type HomeSection = 'overview' | 'mailboxes' | 'analytics';
type Counts = { queued: number; sent: number; pending: number; failed: number; unknown: number;
  deliveryRate: number | null; averageDelayMs: number | null; delaySamples: number };
type Stats = {
  current: Counts; previous: Counts; daily: { date: string; counts: Counts }[];
  accounts: { accountId: number; counts: Counts }[];
  heatmap: number[][]; topSenders: { sender: string; count: number }[]; sendersVisible: boolean;
  recent: { id: number; accountId: number; status: string; queuedAt: number }[]; zone: string;
};

const tr = (ru: string, en: string) => lang === 'ru' ? ru : en;
const number = (value: number) => value.toLocaleString(t.locale);
const dateLabel = (date: string) => new Date(date + 'T12:00:00').toLocaleDateString(t.locale, { month: 'short', day: 'numeric' });
const statusText = (status: string) => {
  switch (status) {
    case 'SENT': return tr('Отправлено', 'Sent');
    case 'DEAD': return tr('Ошибка', 'Failed');
    case 'UNKNOWN': return tr('Не подтверждено', 'Unconfirmed');
    case 'PROCESSING': return tr('Отправляется', 'Sending');
    case 'RETRY': return tr('Ожидает повтора', 'Retry scheduled');
    default: return tr('В очереди', 'Queued');
  }
};
const formatDelay = (ms: number) => ms < 60000
  ? (ms / 1000).toLocaleString(t.locale, { maximumFractionDigits: 1 }) + tr(' с', ' s')
  : (ms / 60000).toLocaleString(t.locale, { maximumFractionDigits: 1 }) + tr(' мин', ' min');

export function MailHomeTabs({ section, onChange }: { section: HomeSection; onChange: (value: HomeSection) => void }) {
  const tabs: { value: HomeSection; title: string; icon: 'pulse' | 'mail' | 'dashboard' }[] = [
    { value: 'overview', title: tr('Обзор', 'Overview'), icon: 'dashboard' },
    { value: 'mailboxes', title: tr('Ящики', 'Mailboxes'), icon: 'mail' },
    { value: 'analytics', title: tr('Аналитика', 'Analytics'), icon: 'pulse' },
  ];
  return <div className="md-tabs" aria-label={tr('Разделы почты', 'Mail sections')}>
    {tabs.map(tab => <button key={tab.value} type="button" className={section === tab.value ? 'selected' : ''}
      aria-pressed={section === tab.value} onClick={() => onChange(tab.value)}>
      <Icon name={tab.icon} size={19} /><span>{tab.title}</span>
    </button>)}
  </div>;
}

function Metric({ title, value, note, tone }: {title: string; value: string; note?: string; tone?: string}) {
  return <div className={'md-metric ' + (tone ?? '')}><span>{title}</span><strong>{value}</strong>{note && <small>{note}</small>}</div>;
}

function DailyChart({ daily }: { daily: Stats['daily'] }) {
  const [metric, setMetric] = useState<'queued' | 'sent'>('queued');
  const max = Math.max(1, ...daily.map(day => day.counts[metric]));
  return <Group title={tr('Динамика уведомлений', 'Notification activity')}>
    <div className="md-chart">
      <div className="md-controls">
        <Chip selected={metric === 'queued'} onClick={() => setMetric('queued')}>{tr('Учтено', 'Queued')}</Chip>
        <Chip selected={metric === 'sent'} onClick={() => setMetric('sent')}>{tr('Отправлено', 'Sent')}</Chip>
      </div>
      <div className="md-plot">
        <div className="md-axis"><span>{number(max)}</span><span>0</span></div>
        <div className="md-bars" role="img" aria-label={tr('Столбчатый график по дням. Значения доступны под графиком.', 'Daily bar chart. Values are available below.')}>
          {daily.map(day => <div key={day.date} className="md-bar-slot" title={dateLabel(day.date) + ': ' + number(day.counts[metric])}>
            <span className="md-bar" style={{ height: (100 * day.counts[metric] / max) + '%' }} />
          </div>)}
        </div>
      </div>
      <div className="md-chart-dates"><span>{daily[0] && dateLabel(daily[0].date)}</span><span>{daily.at(-1) && dateLabel(daily.at(-1)!.date)}</span></div>
      <details className="md-details"><summary>{tr('Значения по дням', 'Daily values')}</summary>
        <div className="md-table-wrap"><table><thead><tr><th>{tr('Дата', 'Date')}</th><th>{tr('Учтено', 'Queued')}</th><th>{tr('Отправлено', 'Sent')}</th></tr></thead>
          <tbody>{[...daily].reverse().map(day => <tr key={day.date}><td>{dateLabel(day.date)}</td><td>{number(day.counts.queued)}</td><td>{number(day.counts.sent)}</td></tr>)}</tbody>
        </table></div>
      </details>
    </div>
  </Group>;
}

function Heatmap({ values }: { values: number[][] }) {
  const weekdays = lang === 'ru' ? ['Пн', 'Вт', 'Ср', 'Чт', 'Пт', 'Сб', 'Вс'] : ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
  const max = Math.max(1, ...values.flat());
  return <Group title={tr('Активность по часам', 'Activity by hour')} footer={tr('Местное время. Чем ярче ячейка, тем больше писем попало в очередь.', 'Local time. Brighter cells indicate more queued messages.')}>
    <div className="md-heat"><div className="md-heat-hours"><span>00</span><span>06</span><span>12</span><span>18</span><span>23</span></div>
      {values.map((row, day) => <div key={weekdays[day]} className="md-heat-row">
        <span>{weekdays[day]}</span><div className="md-heat-cells">
          {row.map((count, hour) => <div key={hour} className="md-heat-cell" style={{ opacity: count === 0 ? 0.12 : 0.3 + 0.7 * count / max }}
            title={weekdays[day] + ' ' + String(hour).padStart(2, '0') + ':00 · ' + number(count)} />)}
        </div>
      </div>)}
      <details className="md-details"><summary>{tr('Итого по часам', 'Hourly totals')}</summary>
        <div className="md-table-wrap"><table><tbody>{Array.from({ length: 24 }, (_, hour) => <tr key={hour}><td>{String(hour).padStart(2, '0')}:00</td><td>{number(values.reduce((sum, row) => sum + (row[hour] ?? 0), 0))}</td></tr>)}</tbody></table></div>
      </details>
    </div>
  </Group>;
}

export function MailDashboard({ section, accounts, onOpen, onHistory, onMailboxes, onAnalytics }: {
  section: 'overview' | 'analytics'; accounts: Account[]; onOpen: (account: Account) => void;
  onHistory: () => void; onMailboxes: () => void; onAnalytics: () => void;
}) {
  const [days, setDays] = useState(7);
  const [account, setAccount] = useState('');
  const [revision, refresh] = useState(0);
  const overview = section === 'overview';
  const selected = !overview && accounts.some(item => String(item.id) === account) ? account : '';
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  const query = new URLSearchParams({ days: String(overview ? 7 : days), zone });
  if (selected) query.set('accountId', selected);
  const path = '/notifications/stats?' + query.toString();
  const key = path + ':' + revision;
  const [result, setResult] = useState<{ key: string; stats: Stats | null } | null>(null);
  useEffect(() => {
    let active = true;
    void (async () => {
      try {
        const response = await request(path);
        const stats = response.ok ? await response.json() as Stats : null;
        if (active) setResult({ key, stats });
      } catch {
        if (active) setResult({ key, stats: null });
      }
    })();
    return () => { active = false; };
  }, [path, key]);

  const loading = result?.key !== key;
  const stats = loading ? null : result?.stats ?? null;
  const ready = accounts.filter(item => statusTone(item) === 'ok').length;
  const issues = accounts.filter(item => statusTone(item) === 'error').length;
  const change = stats ? stats.current.queued - stats.previous.queued : 0;
  const delta = (change > 0 ? '+' : '') + number(change);
  const scopeNote = tr('Только письма, добавленные в очередь уведомлений. Отфильтрованные письма и история до учёта не включены. «Отправлено» — текущий результат доставки для писем этого периода, а не все письма в ящике.', 'Only mail admitted to the notification queue. Filtered mail and unavailable older history are excluded. Sent reflects the current delivery result for mail queued in the period, not all mailbox messages.');

  return <div className="md-dashboard">
    {overview ? <>
      <div className="md-metrics">
        <Metric title={tr('Мои ящики', 'My mailboxes')} value={number(accounts.length)} note={tr('Подключено', 'Connected')} />
        <Metric title={tr('Работают', 'Working')} value={number(ready)} tone="good" note={tr('Без ошибок и паузы', 'No errors or pause')} />
        <Metric title={tr('Проблемы', 'Issues')} value={number(issues)} tone="bad" />
        <Metric title={tr('Прочие статусы', 'Other states')} value={number(accounts.length - ready - issues)} />
      </div>
      <Group title={tr('Почтовые ящики', 'Mailboxes')}>
        {accounts.map(item => <button key={item.id} type="button" className="row mailbox-row" onClick={() => onOpen(item)}>
          <Avatar text={displayName(item)} /><span className="row-text"><span className="row-title">{displayName(item)}</span>
            <StatusLine tone={statusTone(item)}>{statusLabel(item)}</StatusLine></span>
          <Icon name="chevron-right" size={14} className="row-chevron" />
        </button>)}
        <Row accent title={tr('Управление ящиками', 'Manage mailboxes')} onClick={onMailboxes} />
      </Group>
    </> : <>
      <div className="md-controls md-period">
        {[7, 30, 90].map(value => <Chip key={value} selected={days === value} onClick={() => setDays(value)}>{value} {tr('дней', 'days')}</Chip>)}
      </div>
      <Group><label className="md-select">{tr('Почтовый ящик', 'Mailbox')}
        <select value={selected} onChange={event => setAccount(event.target.value)}>
          <option value="">{tr('Все ящики', 'All mailboxes')}</option>
          {accounts.map(item => <option key={item.id} value={item.id}>{displayName(item)}</option>)}
        </select></label></Group>
    </>}
    <div className="md-toolbar"><span>{overview ? tr('Последние 7 дней', 'Last 7 days') : zone}</span>
      <button type="button" onClick={() => refresh(value => value + 1)}>{tr('Обновить', 'Refresh')}</button></div>
    {loading ? <MailLoading label={tr('Загрузка статистики…', 'Loading statistics…')} /> :
      !stats ? <Group><Row title={tr('Не удалось загрузить статистику', 'Could not load statistics')} /><Row accent title={tr('Повторить', 'Retry')} onClick={() => refresh(value => value + 1)} /></Group> : <>
      <div className="md-metrics">
        <Metric title={tr('Писем учтено', 'Mail queued')} value={number(stats.current.queued)} note={delta + tr(' к пред. периоду', ' vs previous period')} />
        <Metric title={tr('Отправлено', 'Sent')} value={number(stats.current.sent)} tone="good" />
        <Metric title={tr('Сегодня учтено', 'Queued today')} value={number(stats.daily.at(-1)?.counts.queued ?? 0)} />
        <Metric title={tr('Вчера учтено', 'Queued yesterday')} value={number(stats.daily.at(-2)?.counts.queued ?? 0)} />
      </div>
      <div className="md-metrics">
        <Metric title={tr('В ожидании', 'Pending')} value={number(stats.current.pending)} />
        <Metric title={tr('Ошибки доставки', 'Delivery failures')} value={number(stats.current.failed)} tone="bad" />
        <Metric title={tr('Не подтверждено', 'Unconfirmed')} value={number(stats.current.unknown)} />
        <Metric title={tr('Доля успешных', 'Success rate')} value={stats.current.deliveryRate == null ? '—' : stats.current.deliveryRate.toLocaleString(t.locale, { maximumFractionDigits: 1 }) + '%'} note={tr('Из известных исходов', 'Of known outcomes')} />
      </div>
      <p className="md-note">{scopeNote} {tr('Сравнение с предыдущим равным периодом до того же местного времени.', 'Compared with the preceding equal calendar period through the same local time.')}</p>
      <DailyChart daily={stats.daily} />
      {overview ? <Group><Row accent title={tr('Подробная аналитика', 'Detailed analytics')} onClick={onAnalytics} /></Group> : <>
        <Group title={tr('Скорость доставки', 'Delivery speed')} footer={tr('От добавления в очередь до подтверждения Telegram; старые записи без времени отправки исключены.', 'From queue insertion to Telegram confirmation; older records without delivery time are excluded.')}>
          <Row title={tr('Средняя задержка', 'Average delay')} value={stats.current.averageDelayMs == null ? '—' : formatDelay(stats.current.averageDelayMs)} />
          <Row title={tr('Записей с точным временем', 'Timed deliveries')} value={number(stats.current.delaySamples)} />
        </Group>
        <Heatmap values={stats.heatmap} />
        <Group title={tr('По ящикам', 'By mailbox')}>
          {stats.accounts.map(item => {
            const mailbox = accounts.find(box => box.id === item.accountId);
            return mailbox ? <div className="md-breakdown" key={item.accountId}><button type="button" onClick={() => onOpen(mailbox)}>{displayName(mailbox)} <Icon name="chevron-right" size={14} /></button>
              <progress max={Math.max(1, stats.current.queued)} value={item.counts.queued} aria-label={tr('Доля писем в очереди', 'Share of queued mail')} />
              <small>{number(item.counts.queued)} {tr('учтено', 'queued')} · {number(item.counts.sent)} {tr('отправлено', 'sent')} · {number(item.counts.pending)} {tr('ожидают', 'pending')} · {number(item.counts.failed)} {tr('ошибок', 'failed')} · {number(item.counts.unknown)} {tr('не подтверждено', 'unconfirmed')}</small></div> : null;
          })}
        </Group>
        <Group title={tr('Частые отправители', 'Top senders')}>
          {!stats.sendersVisible ? <Row title={tr('Скрыто настройками конфиденциальности', 'Hidden by privacy settings')} /> :
            stats.topSenders.length === 0 ? <Row title={tr('Нет доступных данных', 'No available data')} /> :
            stats.topSenders.map(sender => <div className="md-breakdown" key={sender.sender}><div className="md-sender"><span>{sender.sender}</span><strong>{number(sender.count)}</strong></div>
              <progress max={Math.max(1, stats.topSenders[0].count)} value={sender.count} aria-label={tr('Количество писем', 'Message count')} /></div>)}
        </Group>
      </>}
      <Group title={tr('Последние уведомления', 'Recent notifications')}>
        {stats.recent.length === 0 && <Row title={tr('За этот период уведомлений нет', 'No notifications in this period')} />}
        {stats.recent.map(event => <div key={event.id} className="md-event"><div><strong>{accounts.find(box => box.id === event.accountId)?.name || tr('Ящик', 'Mailbox')}</strong>
          <small>{new Date(event.queuedAt).toLocaleString(t.locale)}</small></div><span className={'md-event-status ' + event.status.toLowerCase()}>{statusText(event.status)}</span></div>)}
        <Row accent title={tr('История доставки', 'Delivery history')} onClick={onHistory} />
      </Group>
    </>}
  </div>;
}
