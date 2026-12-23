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
  const [picked, setPicked] = useState<string | null>(null);
  const active = daily.find(day => day.date === picked) ?? daily.at(-1);
  const max = Math.max(1, ...daily.map(day => day.counts.queued));
  return <Group title={tr('Почтовая активность', 'Mail activity')}>
    <div className="md-chart">
      <div className="md-chart-value" role="status">{active && <><span>{dateLabel(active.date)}</span><strong>{number(active.counts.queued)} {tr('писем', 'messages')}</strong></>}</div>
      <div className="md-plot">
        <div className="md-axis"><span>{number(max)}</span><span>0</span></div>
        <div className="md-bars" role="group" aria-label={tr('Столбчатый график по дням. Значения доступны под графиком.', 'Daily bar chart. Values are available below.')}>
          {daily.map(day => <button type="button" key={day.date} className="md-bar-slot" aria-pressed={active?.date === day.date} aria-label={dateLabel(day.date) + ': ' + number(day.counts.queued)} onClick={() => setPicked(day.date)}>
            <span className="md-bar" style={{ height: day.counts.queued === 0 ? '3px' : (100 * day.counts.queued / max) + '%' }} />
          </button>)}
        </div>
      </div>
      <div className="md-chart-dates"><span>{daily[0] && dateLabel(daily[0].date)}</span><span>{daily.at(-1) && dateLabel(daily.at(-1)!.date)}</span></div>
      <details className="md-details"><summary>{tr('Значения по дням', 'Daily values')}</summary>
        <div className="md-table-wrap"><table><thead><tr><th>{tr('Дата', 'Date')}</th><th>{tr('Письма', 'Mail')}</th></tr></thead>
          <tbody>{[...daily].reverse().map(day => <tr key={day.date}><td>{dateLabel(day.date)}</td><td>{number(day.counts.queued)}</td></tr>)}</tbody>
        </table></div>
      </details>
    </div>
  </Group>;
}

type BlockId = 'summary' | 'mailboxes' | 'activity' | 'senders' | 'distribution' | 'history';
type LayoutItem = { id: BlockId; visible: boolean };
const layoutKey = 'mailbot.overview.layout.v1';
const defaultLayout = (expanded = false): LayoutItem[] => (['summary', 'mailboxes', 'activity', 'senders', 'distribution', 'history'] as BlockId[]).map(id => ({ id, visible: expanded || (id !== 'senders' && id !== 'distribution') }));
function loadLayout(): LayoutItem[] {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(layoutKey) ?? 'null');
    const defaults = defaultLayout();
    if (!Array.isArray(raw)) return defaults;
    const valid = defaults.map(x => x.id);
    const result: LayoutItem[] = [];
    for (const item of raw) if (item && valid.includes(item.id) && typeof item.visible === 'boolean' && !result.some(x => x.id === item.id)) result.push({id: item.id, visible: item.visible});
    return [...result, ...defaults.filter(x => !result.some(y => y.id === x.id))];
  } catch { return defaultLayout(); }
}
const blockTitle = (id: BlockId) => ({summary: tr('Сводка по письмам', 'Mail summary'), mailboxes: tr('Почтовые ящики', 'Mailboxes'), activity: tr('Почтовая активность', 'Mail activity'), senders: tr('Частые отправители', 'Top senders'), distribution: tr('Распределение по ящикам', 'By mailbox'), history: tr('История доставки', 'Delivery history')})[id];

export function MailDashboard({ section, accounts, onOpen, onHistory, onMailboxes, onAnalytics }: {
  section: 'overview' | 'analytics'; accounts: Account[]; onOpen: (account: Account) => void;
  onHistory: () => void; onMailboxes: () => void; onAnalytics: () => void;
}) {
  const [layout, setLayout] = useState(loadLayout);
  const [editing, setEditing] = useState(false);
  const save = (next: LayoutItem[]) => { setLayout(next); try { localStorage.setItem(layoutKey, JSON.stringify(next)); } catch { /* storage unavailable */ } };
  const move = (index: number, offset: number) => { const next = [...layout]; const target = index + offset; if (target < 0 || target >= next.length) return; [next[index], next[target]] = [next[target], next[index]]; save(next); };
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
  const change = stats ? stats.current.queued - stats.previous.queued : 0;
  const delta = (change > 0 ? '+' : '') + number(change);
  const scopeNote = tr('Учитываются письма, для которых создано уведомление. Отфильтрованные письма не включены.', 'Counts include mail queued for notifications, excluding filtered mail.');

  const byMailbox = stats && (<Group title={tr('По ящикам', 'By mailbox')}>
          {stats.accounts.map(item => {
            const mailbox = accounts.find(box => box.id === item.accountId);
            return mailbox ? <div className="md-breakdown" key={item.accountId}><button type="button" onClick={() => onOpen(mailbox)}>{displayName(mailbox)} <Icon name="chevron-right" size={14} /></button>
              <progress max={Math.max(1, stats.current.queued)} value={item.counts.queued} aria-label={tr('Доля писем в очереди', 'Share of queued mail')} />
              <small>{number(item.counts.queued)} {tr('писем', 'messages')} · {number(stats.current.queued ? Math.round(1000 * item.counts.queued / stats.current.queued) / 10 : 0)}%</small></div> : null;
          })}
        </Group>);
  const topSenders = stats && (<Group title={tr('Частые отправители', 'Top senders')}>
          {!stats.sendersVisible ? <Row title={tr('Скрыто настройками конфиденциальности', 'Hidden by privacy settings')} /> :
            stats.topSenders.length === 0 ? <Row title={tr('Нет доступных данных', 'No available data')} /> :
            stats.topSenders.map(sender => <div className="md-breakdown" key={sender.sender}><div className="md-sender"><span className="md-sender-identity">{sender.sender.includes('<') && sender.sender.endsWith('>') ? <><span>{sender.sender.slice(0, sender.sender.lastIndexOf('<')).trim().replace(/^"|"$/g, '') || sender.sender.slice(sender.sender.lastIndexOf('<') + 1, -1)}</span>{sender.sender.slice(0, sender.sender.lastIndexOf('<')).trim().replace(/^"|"$/g, '').toLowerCase() !== sender.sender.slice(sender.sender.lastIndexOf('<') + 1, -1).toLowerCase() && sender.sender.slice(0, sender.sender.lastIndexOf('<')).trim() && <small>{sender.sender.slice(sender.sender.lastIndexOf('<') + 1, -1)}</small>}</> : sender.sender}</span><strong>{number(sender.count)}</strong></div>
              <progress max={Math.max(1, stats.topSenders[0].count)} value={sender.count} aria-label={tr('Количество писем', 'Message count')} /></div>)}
        </Group>);
  const blocks = {
    summary: <>{stats && <div className="md-metrics">
        <Metric title={tr('Писем сегодня', 'Mail today')} value={number(stats.daily.at(-1)?.counts.queued ?? 0)} note={tr('Вчера: ', 'Yesterday: ') + number(stats.daily.at(-2)?.counts.queued ?? 0)} />
        <Metric title={tr('За неделю', 'This week')} value={number(stats.current.queued)} note={tr('Последние 7 дней', 'Last 7 days')} />
      </div>}</>,
    mailboxes: (<Group title={tr('Почтовые ящики', 'Mailboxes')}>
        {accounts.map(item => <button key={item.id} type="button" className="row mailbox-row" onClick={() => onOpen(item)}>
          <Avatar text={displayName(item)} /><span className="row-text"><span className="row-title">{displayName(item)}</span>
            <StatusLine tone={statusTone(item)}>{statusLabel(item)}</StatusLine></span>
          {stats && <span className="row-subtitle">{number(stats.accounts.find(box => box.accountId === item.id)?.counts.queued ?? 0)} {tr('за 7 дн.', 'in 7 days')}</span>}
          <Icon name="chevron-right" size={14} className="row-chevron" />
        </button>)}
        <Row accent title={tr('Управление ящиками', 'Manage mailboxes')} onClick={onMailboxes} />
      </Group>),
    activity: <><div className="md-toolbar"><span>{tr('Последние 7 дней', 'Last 7 days')}</span><button type="button" onClick={() => refresh(value => value + 1)}>{tr('Обновить', 'Refresh')}</button></div>{loading ? <MailLoading label={tr('Загрузка статистики…', 'Loading statistics…')} /> : !stats ? <Group><Row title={tr('Не удалось загрузить статистику', 'Could not load statistics')} /><Row accent title={tr('Повторить', 'Retry')} onClick={() => refresh(value => value + 1)} /></Group> : <><DailyChart key={path} daily={stats.daily} /><Group><Row accent title={tr('Подробная аналитика', 'Detailed analytics')} onClick={onAnalytics} /></Group><p className="md-note">{scopeNote}</p></>}</>,
    senders: topSenders,
    distribution: byMailbox,
    history: <Group><Row accent title={tr('История доставки', 'Delivery history')} onClick={onHistory} /></Group>,
  };
  return <div className="md-dashboard">
    {overview ? <>
      <button type="button" className="md-overview-toggle" aria-expanded={editing} onClick={() => setEditing(v => !v)}>{tr('Настроить обзор', 'Customize overview')}</button>
      {editing && <Group><div className="md-overview-editor"><div className="md-controls"><Chip selected={false} onClick={() => save(defaultLayout())}>{tr('Компактный', 'Compact')}</Chip><Chip selected={false} onClick={() => save(defaultLayout(true))}>{tr('Расширенный', 'Expanded')}</Chip></div>{layout.map((item, index) => <div className="md-overview-option" key={item.id}><label><input type="checkbox" checked={item.visible} onChange={event => save(layout.map(x => x.id === item.id ? {...x, visible: event.target.checked} : x))} />{blockTitle(item.id)}</label><button type="button" disabled={index === 0} aria-label={tr('Выше', 'Move up')} onClick={() => move(index, -1)}>↑</button><button type="button" disabled={index === layout.length - 1} aria-label={tr('Ниже', 'Move down')} onClick={() => move(index, 1)}>↓</button></div>)}<button type="button" onClick={() => save(defaultLayout())}>{tr('Сбросить настройки', 'Reset settings')}</button></div></Group>}
      {layout.filter(item => item.visible).map(item => <div className="md-overview-block" key={item.id}>{blocks[item.id]}</div>)}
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
    {!overview && <><div className="md-toolbar"><span>{overview ? tr('Последние 7 дней', 'Last 7 days') : zone}</span>
      <button type="button" onClick={() => refresh(value => value + 1)}>{tr('Обновить', 'Refresh')}</button></div>
    {loading ? <MailLoading label={tr('Загрузка статистики…', 'Loading statistics…')} /> :
      !stats ? <Group><Row title={tr('Не удалось загрузить статистику', 'Could not load statistics')} /><Row accent title={tr('Повторить', 'Retry')} onClick={() => refresh(value => value + 1)} /></Group> : <>
      {!overview && <div className="md-metrics">
        <Metric title={tr('Писем за период', 'Mail in period')} value={number(stats.current.queued)} />
        <Metric title={tr('К предыдущему периоду', 'Vs previous period')} value={delta} />
      </div>}
      <DailyChart key={path} daily={stats.daily} />
      {<>
        {byMailbox}
        {topSenders}
      </>}
      <p className="md-note">{scopeNote}</p>
    </>}
    <Group><Row accent title={tr('История доставки', 'Delivery history')} onClick={onHistory} /></Group></>}
  </div>;
}
