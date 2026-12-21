import { useCallback, useEffect, useState } from 'react'
import { SupportScreen } from './Support'
import { MailLoading } from '../MailLoading'
import { errorText, request } from '../api'
import { openTelegramLink } from '../telegram'
import type { Notify } from '../types'
import { Avatar, Chip, Group, Icon, Row, ScreenHeader, SwitchRow, type IconName } from '../ui'

// Админ-панель. Видна только админам из .env (сервер тоже проверяет), поэтому тексты только на русском

interface AdminEvent {
  userId: number;
  name: string;
  step: string;
  title: string;
  detail?: string | null;
  at: number;
}

interface Overview {
  days: number;
  usersTotal: number;
  usersNew: number;
  usersActiveWeek: number;
  usersBlocked: number;
  cohort: number;
  cohortConnected: number;
  paid: number;
  trials: number;
  revenue30: number;
  revenueTotal: number;
  billingEnabled: boolean;
  mailboxes: number;
  mailboxesOk: number;
  mailboxesError: number;
  mailboxesConnecting: number;
  sentDay: number;
  sentWeek: number;
  deadWeek: number;
  queued: number;
  stuck: number;
  stuckWithError: number;
  uptimeMillis: number;
  lastBackupAt?: number | null;
  events: AdminEvent[];
}

interface UserItem {
  id: number;
  name: string;
  username?: string | null;
  plan: string;
  trial: boolean;
  mailboxes: number;
  mailboxErrors: number;
  lastSeenAt: number;
  firstSeenAt?: number | null;
  blocked: boolean;
  admin: boolean;
}

interface UsersPage {
  total: number;
  counts: Record<string, number>;
  items: UserItem[];
}

interface UserCard {
  id: number;
  name: string;
  username?: string | null;
  firstSeenAt?: number | null;
  lastSeenAt?: number | null;
  blocked: boolean;
  admin: boolean;
  language: string;
  plan: string;
  source?: string | null;
  expiresAt?: number | null;
  lifetime: boolean;
  recurring: boolean;
  renewalCancelled: boolean;
  trialAccess?: string;
  trialDays?: number;
  lastPayment?: { amount: number; offer: string; at: number } | null;
  startSource?: string | null;
  mailboxes: { id: number; email: string; host: string; forward: boolean; status: string; problem?: string | null; paused: boolean }[];
  funnel: AdminEvent[];
}

export type AdminSection = 'overview' | 'users' | 'funnel' | 'analytics' | 'system' | 'money' | 'support';
export type UserFilter = 'all' | 'paid' | 'free' | 'nobox' | 'errors';

const PLAN_NAMES: Record<string, string> = { FREE: 'Free', PRO: 'Pro', BUSINESS: 'Business' };

const SOURCE_NAMES: Record<string, string> = {
  TRIAL: 'пробный период',
  STARS: 'оплачено звездами',
  GRANT: 'выдано админом',
  INVITE: 'по ссылке-приглашению',
  REFERRAL: 'награда за друзей',
};

// Сегодня - время, вчера - «вчера», иначе дата
function when(millis?: number | null): string {
  if (!millis) return '-';
  const date = new Date(millis);
  const now = new Date();
  const time = date.toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' });
  if (date.toDateString() === now.toDateString()) return time;
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (date.toDateString() === yesterday.toDateString()) return `вчера, ${time}`;
  return date.toLocaleDateString('ru-RU', {
    day: 'numeric', month: 'short', year: date.getFullYear() === now.getFullYear() ? undefined : 'numeric',
  });
}

function fullDate(millis?: number | null): string {
  if (!millis) return '-';
  return new Date(millis).toLocaleDateString('ru-RU', { day: 'numeric', month: 'long', year: 'numeric' });
}

// Короткая дата для строк: «7 нояб.» или «7 нояб. 2025»
function shortDate(millis?: number | null): string {
  if (!millis) return '-';
  const date = new Date(millis);
  return date.toLocaleDateString('ru-RU', {
    day: 'numeric', month: 'short', year: date.getFullYear() === new Date().getFullYear() ? undefined : 'numeric',
  });
}

function plural(n: number, one: string, few: string, many: string): string {
  const mod10 = n % 10;
  const mod100 = n % 100;
  if (mod10 === 1 && mod100 !== 11) return one;
  if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) return few;
  return many;
}

const percent = (part: number, total: number) => (total > 0 ? Math.round((part * 100) / total) : 0);

function PlanPill({ plan, trial }: { plan: string; trial?: boolean }) {
  return (
    <span className={`plan-pill plan-pill-${plan.toLowerCase()} admin-pill`}>
      {PLAN_NAMES[plan] ?? plan}{trial ? ' · проб.' : ''}
    </span>
  );
}

// Загрузка JSON админ-API: null - ошибка (текст ушел в notify)
async function load<T>(path: string, notify: Notify, method: 'GET' | 'POST' | 'DELETE' = 'GET', body?: unknown): Promise<T | null> {
  try {
    const response = await request(`/admin${path}`, method, body);
    if (!response.ok) {
      notify('error', await errorText(response, 'Админ-панель'));
      return null;
    }
    return (await response.json()) as T;
  } catch {
    notify('error', 'Нет связи с сервером');
    return null;
  }
}

const SECTIONS: { id: AdminSection; label: string; icon: IconName }[] = [
  { id: 'overview', icon: 'dashboard', label: 'Обзор' },
  { id: 'users', icon: 'group', label: 'Люди' },
  { id: 'funnel', icon: 'filter', label: 'Воронка' },
  { id: 'analytics', icon: 'dashboard', label: 'Аналитика' },
  { id: 'system', icon: 'pulse', label: 'Система' },
  { id: 'money', icon: 'wallet', label: 'Деньги' },
  { id: 'support', icon: 'send', label: 'Поддержка' },
];

/** Вкладка «Админ»: обзор, люди, воронка, система, деньги. */
export function AdminTab({ section, onSection, filter, onFilter, onOpenUser, onBroadcast, notify }: {
  section: AdminSection;
  onSection: (section: AdminSection) => void;
  filter: UserFilter;
  onFilter: (filter: UserFilter) => void;
  onOpenUser: (id: number) => void;
  onBroadcast: () => void;
  notify: Notify;
}) {
  const content = (() => {
    switch (section) {
      case 'overview':
        return (
          <AdminOverview
            notify={notify}
            onOpenUser={onOpenUser}
            onUsers={(value) => { onFilter(value); onSection('users'); }}
            onFunnel={() => onSection('funnel')}
            onAnalytics={() => onSection('analytics')}
            onSystem={() => onSection('system')}
            onBroadcast={onBroadcast}
          />
        );
      case 'users':
        return <AdminUsers filter={filter} onFilter={onFilter} onOpenUser={onOpenUser} notify={notify} />;
      case 'funnel':
        return <AdminFunnel notify={notify} onOpenUser={onOpenUser} />;
      case 'analytics':
        return <AdminAnalytics notify={notify} />;
      case 'system':
        return <AdminSystem notify={notify} onOpenUser={onOpenUser} />;
      case 'support':
        return <SupportScreen admin notify={notify} />;
      case 'money':
        return <AdminMoney notify={notify} onOpenUser={onOpenUser} />;
    }
  })();
  return (
    <div className="screen admin-screen">
      <ScreenHeader large title="Админ" />
      <div className="segmented admin-sections" role="tablist" aria-label="Разделы админки">
        {SECTIONS.map((item) => (
          <button key={item.id} type="button" role="tab" aria-selected={section === item.id} onClick={() => onSection(item.id)}>
            <Icon name={item.icon} size={17} />{item.label}
          </button>
        ))}
      </div>
      <div key={section} className="admin-content">{content}</div>
    </div>
  );
}

function Tile({ icon, label, value, note, tone, onClick }: {
  icon: IconName;
  label: string;
  value: string | number;
  note?: string;
  tone?: 'ok' | 'warn' | 'error';
  onClick?: () => void;
}) {
  const content = (
    <>
      <span className="tile-label">
        <span className={'section-symbol symbol-' + icon}><Icon name={icon} size={16} /></span>
        {label}
        {onClick && <Icon name="chevron-right" size={13} className="tile-arrow" />}
      </span>
      <span key={String(value)} className={tone ? `tile-value tone-text-${tone}` : 'tile-value'}>{value}</span>
      {note && <span className="tile-note">{note}</span>}
    </>
  );
  return onClick
    ? <button type="button" className="tile" onClick={onClick}>{content}</button>
    : <div className="tile">{content}</div>;
}

function AdminOverview({ notify, onOpenUser, onUsers, onBroadcast, onFunnel, onAnalytics, onSystem }: {
  onAnalytics: () => void;
  onFunnel: () => void;
  onSystem: () => void;
  notify: Notify;
  onOpenUser: (id: number) => void;
  onUsers: (filter: UserFilter) => void;
  onBroadcast: () => void;
}) {
  const [data, setData] = useState<Overview | null>(null);

  useEffect(() => {
    load<Overview>('/overview', notify).then(setData);
  }, [notify]);

  if (!data) return <MailLoading label="Загружаю…" />;

  const systemOk = data.mailboxesError === 0 && data.deadWeek === 0;
  const uptimeDays = Math.floor(data.uptimeMillis / 86_400_000);
  const uptimeHours = Math.floor((data.uptimeMillis % 86_400_000) / 3_600_000);

  return (
    <>
      <div className="admin-period">
        <span>За {data.days} дней</span>
        <button className="text-button" type="button" onClick={onAnalytics}>Заходили за неделю · <b>{data.usersActiveWeek}</b> <Icon name="chevron-right" size={13} /></button>
      </div>
      <div className="tiles">
        <Tile icon="group" label="Пользователей" value={data.usersTotal} note={`+${data.usersNew} новых`} onClick={() => onUsers('all')} />
        <Tile icon="mail"
          label="Подключили ящик"
          onClick={onFunnel}
          value={data.cohort ? `${percent(data.cohortConnected, data.cohort)}%` : '—'}
          note={`${data.cohortConnected} из ${data.cohort} новых`}
        />
        <Tile icon="star" label="Pro и Business" value={data.paid} note={`${data.trials} на пробном Pro`} onClick={() => onUsers('paid')} />
        <Tile icon="pulse"
          label="Система"
          value={!systemOk ? 'Ошибки' : data.mailboxesConnecting ? 'Запуск' : data.mailboxes ? 'Норма' : '—'}
          tone={!systemOk || data.mailboxesConnecting ? 'warn' : data.mailboxes ? 'ok' : undefined}
          note={data.mailboxesError > 0
            ? `${data.mailboxesError} ${plural(data.mailboxesError, 'ящик', 'ящика', 'ящиков')} с ошибкой`
            : data.deadWeek ? `Не доставлено за неделю · ${data.deadWeek}`
              : `Работают ${data.mailboxesOk} из ${data.mailboxes}`}
          onClick={data.mailboxesError > 0 ? () => onUsers('errors') : onSystem}
        />
      </div>

      <Group>
        <Row icon="send" iconBg="#2F6FB5" title="Рассылка" subtitle="Сообщение всем или части пользователей" chevron onClick={onBroadcast} />
      </Group>

      {data.stuck > 0 && (
        <Group>
          <Row
            icon="group"
            iconBg="#8A6A2B"
            title={`${data.stuck} ${plural(data.stuck, 'человек', 'человека', 'человек')} не ${plural(data.stuck, 'подключил', 'подключили', 'подключили')} ящик`}
            subtitle={`Новые за ${data.days} дней · с ошибкой подключения ${data.stuckWithError}`}
            chevron
            onClick={onFunnel}
          />
        </Group>
      )}

      <Group icon="mail" title="Письма">
        <Row title="Доставлено за сутки" value={data.sentDay} />
        <Row title="За неделю" value={data.sentWeek} />
        <Row title="Не доставлено за неделю" value={<span className={data.deadWeek > 0 ? 'tone-text-error' : undefined}>{data.deadWeek}</span>} />
        <Row title="В очереди сейчас" value={data.queued} />
      </Group>

      {data.billingEnabled && (
        <Group icon="wallet" title="Деньги">
          <Row title="Доход за 30 дней" value={`${data.revenue30} ⭐`} />
          <Row title="Всего" value={`${data.revenueTotal} ⭐`} />
        </Group>
      )}

      {data.events.length > 0 && (
        <Group icon="pulse" title="Последние события">
          {data.events.map((event) => (
            <Row
              key={`${event.userId}-${event.step}-${event.at}`}
              title={event.name}
              subtitle={event.detail ? `${event.title} · ${event.detail}` : event.title}
              value={when(event.at)}
              onClick={() => onOpenUser(event.userId)}
            />
          ))}
        </Group>
      )}

      <p className="group-footer">
        Без перезапуска: {uptimeDays} д {uptimeHours} ч · последний бэкап: {data.lastBackupAt ? when(data.lastBackupAt) : 'еще не было'}
        {' · '}заблокировали бота: {data.usersBlocked}
      </p>
    </>
  );
}

const FILTERS: { id: UserFilter; label: string }[] = [
  { id: 'all', label: 'Все' },
  { id: 'paid', label: 'Pro и Business' },
  { id: 'free', label: 'Free' },
  { id: 'nobox', label: 'Без ящика' },
  { id: 'errors', label: 'С ошибкой' },
];

function AdminUsers({ filter, onFilter, onOpenUser, notify }: {
  filter: UserFilter;
  onFilter: (filter: UserFilter) => void;
  onOpenUser: (id: number) => void;
  notify: Notify;
}) {
  const [input, setInput] = useState('');
  const [query, setQuery] = useState('');
  const [page, setPage] = useState<UsersPage | null>(null);

  useEffect(() => {
    const timer = setTimeout(() => setQuery(input.trim()), 350);
    return () => clearTimeout(timer);
  }, [input]);

  useEffect(() => {
    let alive = true;
    const params = new URLSearchParams({ filter, limit: '200' });
    if (query) params.set('q', query);
    load<UsersPage>(`/users?${params}`, notify).then((value) => {
      if (alive && value) setPage(value);
    });
    return () => {
      alive = false;
    };
  }, [filter, query, notify]);

  return (
    <>
      <label className="search-field">
        <Icon name="search" size={18} />
        <input
          type="search"
          placeholder="ID, @username или имя"
          value={input}
          onChange={(event) => setInput(event.target.value)}
          aria-label="Поиск пользователя"
        />
      </label>

      <div className="chips people-filters" role="group" aria-label="Фильтр пользователей">
        {FILTERS.map((item) => (
          <Chip key={item.id} selected={filter === item.id} onClick={() => onFilter(item.id)}>
            {item.label}{page?.counts[item.id] !== undefined && <span className="chip-count">{page.counts[item.id]}</span>}
          </Chip>
        ))}
      </div>

      {!page && <MailLoading label="Загружаю…" />}
      {page && page.items.length === 0 && <p className="empty">Никого не нашлось</p>}

      {page && page.items.length > 0 && (
        <Group className="people-list" title={`Найдено · ${page.total}`} footer={page.total > page.items.length ? `Показаны ${page.items.length} из ${page.total}: уточните поиск` : undefined}>
          {page.items.map((user) => {
            const boxes = user.mailboxes === 0
              ? 'ящика нет'
              : `${user.mailboxes} ${plural(user.mailboxes, 'ящик', 'ящика', 'ящиков')}`;
            return (
              <button key={user.id} type="button" className="row mailbox-row admin-user-row" onClick={() => onOpenUser(user.id)}>
                <Avatar text={user.name} />
                <span className="row-text">
                  <span className="person-heading">
                    <bdi>{user.name}</bdi>
                    <span className="person-time">{when(user.lastSeenAt)}</span>
                  </span>
                  <bdi className="row-subtitle">{user.username ? `@${user.username}` : String(user.id)}</bdi>
                  <span className="person-tags">
                    <PlanPill plan={user.plan} trial={user.trial} />
                    {user.admin && <span className="badge">админ</span>}
                    <span>{boxes}</span>
                    {user.mailboxErrors > 0 && <span className="tone-text-error">ошибка ящика</span>}
                    {user.blocked && <span className="tone-text-warn">заблокировал бота</span>}
                  </span>
                </span>
              </button>
            );
          })}
        </Group>
      )}
    </>
  );
}

const TERMS: { id: string; label: string; words: string }[] = [
  { id: '7d', label: '7 дн.', words: 'на 7 дней' },
  { id: '1m', label: '1 мес.', words: 'на месяц' },
  { id: '3m', label: '3 мес.', words: 'на 3 месяца' },
  { id: '1y', label: '1 год', words: 'на год' },
  { id: 'forever', label: 'Навсегда', words: 'навсегда' },
  { id: 'custom', label: 'Свой', words: '' },
];

const UNITS: { id: 'd' | 'm' | 'y'; label: string }[] = [
  { id: 'd', label: 'дней' },
  { id: 'm', label: 'месяцев' },
  { id: 'y', label: 'лет' },
];

type Confirm = 'revoke' | 'refund' | 'delete' | 'trial' | null;

function trialLabel(card: UserCard): string {
  switch (card.trialAccess) {
    case 'AVAILABLE': return `Доступен на ${card.trialDays} дн.`;
    case 'RESTORED': return `Доступен повторно на ${card.trialDays} дн.`;
    case 'USED': return 'Уже использован';
    case 'TRIAL_ACTIVE': return 'Сейчас действует';
    case 'PLAN_ACTIVE': return 'Есть действующая подписка';
    case 'PAID': return 'Ранее была оплата';
    case 'REWARD': return 'Реферальный бонус';
    case 'DISABLED': return 'Отключён';
    case 'AUTO': return 'Автоматический режим';
    case 'ADMIN': return 'Администратор';
    default: return 'Нет данных';
  }
}

/** Выбор срока: готовые варианты или свой (число дней, месяцев или лет). */
function useTerm(onChange?: () => void) {
  const [term, setTerm] = useState('1m');
  const [amount, setAmount] = useState('45');
  const [unit, setUnit] = useState<'d' | 'm' | 'y'>('d');

  const amountNumber = Number.parseInt(amount, 10);
  const valid = term !== 'custom' || (Number.isFinite(amountNumber) && amountNumber > 0 && amountNumber <= 999);
  const spec = term === 'custom' ? `${amountNumber}${unit}` : term;
  const unitWords = unit === 'd'
    ? plural(amountNumber, 'день', 'дня', 'дней')
    : unit === 'm' ? plural(amountNumber, 'месяц', 'месяца', 'месяцев') : plural(amountNumber, 'год', 'года', 'лет');
  const words = term === 'custom'
    ? `на ${valid ? amountNumber : '…'} ${unitWords}`
    : TERMS.find((item) => item.id === term)?.words ?? '';

  const change = (update: () => void) => {
    update();
    onChange?.();
  };

  const picker = (
    <>
      <div className="chips term-grid" role="group" aria-label="Срок подписки">
        {TERMS.map((item) => (
          <Chip key={item.id} selected={term === item.id} onClick={() => change(() => setTerm(item.id))}>{item.label}</Chip>
        ))}
      </div>
      {term === 'custom' && (
        <div className="admin-custom">
          <input
            type="number"
            inputMode="numeric"
            min={1}
            max={999}
            className="admin-amount"
            value={amount}
            onChange={(event) => change(() => setAmount(event.target.value))}
            aria-label="Срок"
          />
          <div className="chips">
            {UNITS.map((item) => (
              <Chip key={item.id} selected={unit === item.id} onClick={() => change(() => setUnit(item.id))}>{item.label}</Chip>
            ))}
          </div>
        </div>
      )}
    </>
  );

  return { spec, words, valid, picker };
}

/** Карточка пользователя: подписка, ящики, путь по воронке и действия. */
export function AdminUserScreen({ userId, notify, onBack }: { userId: number; notify: Notify; onBack: () => void }) {
  const [card, setCard] = useState<UserCard | null>(null);
  const [missing, setMissing] = useState(false);
  const [plan, setPlan] = useState<'PRO' | 'BUSINESS'>('PRO');
  const grantTerm = useTerm();
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState<Confirm>(null);

  useEffect(() => {
    let active = true;
    void load<UserCard>(`/users/${userId}`, notify).then((value) => {
      if (!active) return;
      if (value) setCard(value);
      else setMissing(true);
    });
    return () => { active = false; };
  }, [userId, notify]);

  const act = async (path: string, method: 'POST' | 'DELETE', body?: unknown, after?: () => void) => {
    setBusy(true);
    try {
      const result = await load<{ message: string; card?: UserCard | null }>(path, notify, method, body);
      if (result) {
        notify('ok', result.message);
        if (result.card) setCard(result.card);
        setConfirm(null);
        after?.();
      }
    } finally {
      setBusy(false);
    }
  };

  if (!card) {
    return (
      <div className="screen admin-screen">
        <ScreenHeader title="Пользователь" onBack={onBack} />
        <p className="empty">{missing ? 'Пользователь не найден' : 'Загружаю…'}</p>
      </div>
    );
  }

  const paidActive = card.plan !== 'FREE' && !card.admin && card.source !== 'TRIAL';

  const subscriptionText = card.admin
    ? 'Business навсегда'
    : card.plan === 'FREE'
      ? 'Free'
      : `${PLAN_NAMES[card.plan]} ${card.lifetime ? 'навсегда' : card.expiresAt ? `до ${fullDate(card.expiresAt)}` : ''}`;
  const subscriptionSource = card.admin ? 'админ из .env' : card.source ? SOURCE_NAMES[card.source] ?? card.source : undefined;

  return (
    <div className="screen admin-screen">
      <ScreenHeader title="" onBack={onBack} />

      <div className="mailbox-hero">
        <Avatar text={card.name} size={60} />
        <div className="mailbox-hero-text">
          <h1 className="screen-title">
            {card.name} <PlanPill plan={card.plan} trial={card.source === 'TRIAL'} />
          </h1>
          <span className="screen-subtitle">
            {card.username ? `@${card.username} · ` : ''}{card.id}
            {card.blocked ? ' · заблокировал бота' : ''}
          </span>
        </div>
      </div>

      {card.username && (
        <button type="button" className="tinted big" onClick={() => openTelegramLink(`https://t.me/${card.username}`)}>
          <Icon name="send" size={18} /> Написать
        </button>
      )}

      <Group icon="star" title="Подписка">
        <Row title={subscriptionText} subtitle={subscriptionSource} />
        {!card.admin && <Row title="Пробный Pro" subtitle={trialLabel(card)} />}
        {!card.admin && card.plan === 'FREE' && card.trialAccess === 'USED' && (
          confirm === 'trial' ? (
            <>
              <Row
                title={busy ? 'Выполняю…' : 'Подтвердить восстановление'}
                subtitle={`Пользователь сможет один раз включить Pro на ${card.trialDays} дн. Тариф останется Free до активации.`}
                accent
                onClick={busy ? undefined : () => act(`/users/${card.id}/reset-trial`, 'POST')}
              />
              <Row title="Отмена" accent onClick={busy ? undefined : () => setConfirm(null)} />
            </>
          ) : (
            <Row title="Восстановить право на пробный Pro" accent onClick={busy ? undefined : () => setConfirm('trial')} />
          )
        )}
        {card.recurring && <Row title="Автопродление" value="включено" />}
        {card.renewalCancelled && <Row title="Автопродление" value="выключено пользователем" />}
        {card.lastPayment && (
          <Row title="Последняя оплата" value={`${card.lastPayment.amount} ⭐ · ${shortDate(card.lastPayment.at)}`} />
        )}
        <Row title="Пришел" value={`${card.startSource ? `${card.startSource} · ` : ''}${shortDate(card.firstSeenAt)}`} />
        <Row title="Последний визит" value={when(card.lastSeenAt)} />
      </Group>

      <Group icon="mail" title={`Ящики: ${card.mailboxes.length}`}>
        {card.mailboxes.length === 0 && <Row title="Ящиков нет" />}
        {card.mailboxes.map((box) => (
          <Row
            key={box.id}
            title={box.email}
            subtitle={[
              box.forward ? 'пересылка' : box.host,
              box.paused ? 'на паузе' : null,
              box.problem,
            ].filter(Boolean).join(' · ')}
            value={<span className={`tone-text-${box.status === 'OK' ? 'ok' : box.status === 'ERROR' ? 'error' : 'warn'}`}>
              {box.status === 'OK' ? 'работает' : box.status === 'ERROR' ? 'ошибка' : 'подключается'}
            </span>}
          />
        ))}
      </Group>

      {!card.admin && (
        <Group icon="sparkle" title="Выдать подписку" footer={paidActive ? 'Если такой тариф уже есть, срок добавится к текущему.' : undefined}>
          <div className="admin-grant">
            <div className="chips plan-choice" role="group" aria-label="Тариф">
              {(['PRO', 'BUSINESS'] as const).map((value) => (
                <Chip key={value} selected={plan === value} onClick={() => setPlan(value)}>{PLAN_NAMES[value]}</Chip>
              ))}
            </div>
            {grantTerm.picker}
            <button
              type="button"
              className="primary big"
              disabled={busy || !grantTerm.valid}
              onClick={() => act(`/users/${card.id}/grant`, 'POST', { plan, term: grantTerm.spec })}
            >
              Выдать {PLAN_NAMES[plan]} {grantTerm.words}
            </button>
          </div>
        </Group>
      )}

      {!card.admin && (
        <Group
          footer={confirm === 'refund'
            ? `Тариф отключится сразу, автопродление отменится, Telegram вернет пользователю ${card.lastPayment?.amount ?? 0} ⭐ за последнюю оплату${card.lastPayment ? ` (от ${fullDate(card.lastPayment.at)})` : ''}. Отменить это нельзя.`
            : confirm === 'revoke'
              ? 'Тариф отключится сразу, автопродление отменится. Звезды не возвращаются.'
              : confirm === 'delete'
                ? 'Удалятся ящики, настройки и история пользователя. Действующая оплаченная подписка сохранится. Отменить это нельзя.'
                : undefined}
        >
          {confirm && confirm !== 'trial' ? (
            <>
              <Row
                title={busy ? 'Выполняю…' : confirm === 'refund' ? 'Отозвать и вернуть' : confirm === 'revoke' ? 'Отозвать' : 'Удалить'}
                danger
                onClick={busy ? undefined : () => {
                  if (confirm === 'delete') act(`/users/${card.id}`, 'DELETE', undefined, onBack);
                  else act(`/users/${card.id}/revoke`, 'POST', { refund: confirm === 'refund' });
                }}
              />
              <Row title="Отмена" accent onClick={() => setConfirm(null)} />
            </>
          ) : (
            <>
              {paidActive && <Row title="Отозвать подписку" danger onClick={() => setConfirm('revoke')} />}
              {paidActive && card.lastPayment && (
                <Row title="Отозвать подписку и вернуть оплату" danger onClick={() => setConfirm('refund')} />
              )}
              <Row title="Удалить данные пользователя" danger onClick={() => setConfirm('delete')} />
            </>
          )}
        </Group>
      )}

      {card.funnel.length > 0 && (
        <Group icon="list" title="Путь">
          {card.funnel.map((event) => (
            <Row key={`${event.step}-${event.at}`} title={event.title} subtitle={event.detail ?? undefined} value={when(event.at)} />
          ))}
        </Group>
      )}
    </div>
  );
}

// --- Аналитика ---

interface ActiveMetric { users: number; complete: boolean }
interface AnalyticsDay { date: string; newUsers: number; activeUsers: number | null }
interface AnalyticsData {
  days: number;
  today: string;
  historyStarted: string;
  newUsers: number;
  previousNewUsers: number;
  active: ActiveMetric;
  previousActive: ActiveMetric;
  dau: ActiveMetric;
  wau: ActiveMetric;
  mau: ActiveMetric;
  daily: AnalyticsDay[];
  retention: { day: number; eligible: number; returned: number }[];
  conversion: { users: number; connected: number; paid: number };
  trial: { users: number; paid: number };
  sources: { source: string; users: number; connected: number; paid: number }[];
  providers: Record<string, number>;
  promotions?: { placement: string; target: string; shown: number | null; clicks: number; trials: number; purchases: number }[];
}

const PROMOTION_LABELS: Record<string, string> = {
  home_pro: 'Карточка Pro',
  home_trial: 'Карточка пробного периода',
  home_business: 'Карточка Business',
  limit_pro: 'Лимит ящиков → Pro',
  limit_business: 'Лимит ящиков → Business',
  search: 'Поиск → Pro',
  filters: 'Фильтры → Pro',
  mail: 'Просмотр писем → Pro',
  group: 'Группы → Business',
};

const statDate = (date: string) => new Date(date + 'T00:00:00Z').toLocaleDateString('ru-RU', {
  day: 'numeric', month: 'short', timeZone: 'UTC',
});
const activeLabel = (metric: ActiveMetric) => metric.complete ? String(metric.users) : '≥' + metric.users;
const signedChange = (current: number, previous: number) => {
  const change = current - previous;
  return (change > 0 ? '+' : '') + change + ' к пред. периоду';
};
const conversionText = (part: number, total: number) => total ? percent(part, total) + '%' : '—';

function DailyAnalyticsChart({ daily, mode }: { daily: AnalyticsDay[]; mode: 'newUsers' | 'activeUsers' }) {
  const max = Math.max(1, ...daily.map(day => day[mode] ?? 0));
  return (
    <div className="analytics-chart-wrap">
      <div className="analytics-axis"><span>{max}</span><span>0</span></div>
      <div className="analytics-plot">
        <div className="analytics-bars" aria-hidden="true">
          {daily.map(day => {
            const value = day[mode];
            return <div key={day.date} className="analytics-bar-cell"
              title={statDate(day.date) + ': ' + (value ?? 'нет данных')}>
              {value === null ? <span className="analytics-unknown" /> :
                <span className="analytics-bar" style={{ height: Math.max(value > 0 ? 2 : 0, value / max * 100) + '%' }} />}
            </div>;
          })}
        </div>
        <div className="analytics-dates"><span>{daily[0] && statDate(daily[0].date)}</span><span>{daily.length > 0 && statDate(daily[daily.length - 1].date)}</span></div>
      </div>
    </div>
  );
}

function AdminAnalytics({ notify }: { notify: Notify }) {
  const [days, setDays] = useState(30);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<{ days: number; revision: number; data: AnalyticsData | null } | null>(null);
  const [chart, setChart] = useState<'newUsers' | 'activeUsers'>('newUsers');

  useEffect(() => {
    let alive = true;
    load<AnalyticsData>('/analytics?days=' + days, notify).then(data => {
      if (alive) setResult({ days, revision, data });
    });
    return () => { alive = false; };
  }, [days, revision, notify]);

  const current = result?.days === days && result.revision === revision;
  const data = current ? result?.data ?? null : null;

  return (
    <>
      <div className="chips period-picker" role="group" aria-label="Период аналитики">
        {[7, 30, 90].map(value => <Chip key={value} selected={days === value} onClick={() => setDays(value)}>{value} дней</Chip>)}
      </div>
      {!current ? <MailLoading label="Загружаю…" /> : !data ? (
        <Group title="Аналитика недоступна"><Row accent title="Повторить" onClick={() => setRevision(value => value + 1)} /></Group>
      ) : (
        <>
          <div className="admin-period">
            <span>Завершённые дни, UTC</span>
            <button type="button" className="text-button" onClick={() => setRevision(value => value + 1)}>Обновить</button>
          </div>
          <div className="tiles">
            <Tile icon="group" label="Новые" value={data.newUsers} note={signedChange(data.newUsers, data.previousNewUsers)} />
            <Tile icon="pulse" label="Активные" value={activeLabel(data.active)}
              note={data.active.complete && data.previousActive.complete ? signedChange(data.active.users, data.previousActive.users) : 'История ещё накапливается'} />
          </div>
          <div className="tiles tiles-3">
            <Tile icon="pulse" label="DAU" value={activeLabel(data.dau)} note="Сегодня" />
            <Tile icon="pulse" label="WAU" value={activeLabel(data.wau)} note="7 дней" />
            <Tile icon="pulse" label="MAU" value={activeLabel(data.mau)} note="30 дней" />
          </div>
          <p className="group-footer analytics-note">
            Активность — обращения к боту или Mini App, включая автообновление открытого приложения. DAU/WAU/MAU включают текущий день.
            Сбор ежедневной истории начат {statDate(data.historyStarted)}; знак ≥ означает неполное покрытие периода. Админы исключены.
          </p>
          <Group title="Динамика аудитории" icon="dashboard">
            <div className="analytics-chart">
              <div className="chips plan-choice" role="group" aria-label="Показатель графика">
                <Chip selected={chart === 'newUsers'} onClick={() => setChart('newUsers')}>Новые</Chip>
                <Chip selected={chart === 'activeUsers'} onClick={() => setChart('activeUsers')}>Активные</Chip>
              </div>
              <DailyAnalyticsChart daily={data.daily} mode={chart} />
              {chart === 'activeUsers' && data.daily.some(day => day.activeUsers === null) && <p className="group-footer">Штриховка — история отсутствует или день сбора неполный.</p>}
              <details className="analytics-details">
                <summary>Значения по дням</summary>
                <div className="analytics-table-scroll">
                  <table className="analytics-table">
                    <thead><tr><th>Дата (UTC)</th><th>Новые</th><th>Активные</th></tr></thead>
                    <tbody>{[...data.daily].reverse().map(day => <tr key={day.date}>
                      <th scope="row">{statDate(day.date)}</th><td>{day.newUsers}</td><td>{day.activeUsers ?? '—'}</td>
                    </tr>)}</tbody>
                  </table>
                </div>
              </details>
            </div>
          </Group>
          <Group icon="group" title="Возвращаемость (Retention)"
            footer="Доля новых пользователей, которые были активны ровно на 1-й, 7-й или 30-й день после даты первого визита. Только полные дни с историей.">
            {data.retention.map(item => (
              <div className="stat-line" key={item.day}>
                <div><span>D{item.day} · {item.returned} из {item.eligible}</span><strong>{conversionText(item.returned, item.eligible)}</strong></div>
                {item.eligible > 0 ? <Meter value={item.returned} total={item.eligible} kind="ok" /> : <small>Пока недостаточно данных</small>}
              </div>
            ))}
          </Group>
          <Group title="Конверсия" icon="filter" footer="Когорты по первому зафиксированному запуску или пробному Pro за выбранные завершённые дни. Результат к текущему моменту; возвращённые платежи не учитываются.">
            <Row title="Запуск → подключение" subtitle={data.conversion.connected + ' из ' + data.conversion.users} value={conversionText(data.conversion.connected, data.conversion.users)} />
            <Row title="Запуск → покупка" subtitle={data.conversion.paid + ' из ' + data.conversion.users} value={conversionText(data.conversion.paid, data.conversion.users)} />
            <Row title="Пробный Pro → первая покупка" subtitle={data.trial.paid + ' из ' + data.trial.users} value={conversionText(data.trial.paid, data.trial.users)} />
          </Group>
          {data.promotions && <Group title="Продвижение тарифов" icon="star"
            footer="Выбранный период включает сегодня (UTC). Первые уникальные показы карточек или переходы из функций; последующие активации и покупки нужного тарифа — на текущий момент. Один пользователь может попасть в несколько строк. Это не доказательство влияния предложения на покупку.">
            {data.promotions.map(item => (
              <div className="stat-line" key={item.placement}>
                <div><span>{PROMOTION_LABELS[item.placement] ?? item.placement}</span><strong>{item.shown === null ? item.clicks : conversionText(item.clicks, item.shown)}</strong></div>
                {item.shown !== null && <Meter value={item.clicks} total={item.shown} />}
                <small className="analytics-source-note">
                  {item.shown !== null && `Увидели: ${item.shown} · `}Перешли: {item.clicks}
                  {item.target === 'PRO' && ` · Trial: ${item.trials}`} · Купили: {item.purchases}
                </small>
              </div>
            ))}
          </Group>}
          <Group icon="share" title="Источники новых пользователей" footer="Первый зафиксированный источник запуска. Для продвижения используйте отдельные ссылки /start с параметром src_…">
            {data.sources.length ? data.sources.map(source => (
              <div className="stat-line" key={source.source}>
                <div><bdi>{source.source}</bdi><strong>{source.users}</strong></div>
                <Meter value={source.users} total={data.conversion.users} />
                <small className="analytics-source-note">Подключили: {source.connected} · купили: {source.paid}</small>
              </div>
            )) : <Row title="Нет зафиксированных источников за период" />}
          </Group>
          <CountsGroup icon="mail" title="Первый выбранный почтовый сервис" counts={data.providers} />
          <p className="group-footer analytics-note">Новые — по сохранённой дате первого визита. Воронка может охватывать меньше пользователей: исторические шаги не восстанавливаются задним числом.</p>
        </>
      )}
    </>
  );
}

// --- Воронка ---

interface FunnelData {
  days: number;
  source?: string | null;
  users: number;
  steps: { key: string; title: string; count: number }[];
  sources: Record<string, number>;
  providers: Record<string, number>;
  errors: Record<string, number>;
  stuck: { userId: number; name: string; startedAt: number; source?: string | null; lastStep: string; error?: string | null }[];
}

const ERROR_NAMES: Record<string, string> = {
  auth: 'неверный пароль',
  host: 'неверный сервер',
  connect: 'нет соединения',
  timeout: 'сервер не ответил',
  limit: 'лимит ящиков',
  input: 'не заполнены поля',
  forward_input: 'пересылка: неверный адрес',
  forward_limit: 'пересылка: лимит ящиков',
};

function Meter({ value, total, kind = 'normal' }: {
  value: number; total: number; kind?: 'normal' | 'error' | 'ok';
}) {
  const ratio = total > 0 ? Math.max(0, Math.min(1, value / total)) : 0;
  return (
    <span className={`stat-track stat-${kind}`} aria-hidden="true">
      <span style={{ width: `${ratio * 100}%` }} />
    </span>
  );
}

function CountsGroup({ title, counts, names, icon }: {
  title: string; counts: Record<string, number>; names?: Record<string, string>; icon: IconName;
}) {
  const entries = Object.entries(counts).sort((a, b) => b[1] - a[1]);
  if (!entries.length) return null;
  const total = entries.reduce((sum, [, count]) => sum + count, 0);
  return (
    <Group title={title} icon={icon}>
      {entries.map(([key, count]) => (
        <div className="stat-line" key={key}>
          <div><bdi>{names?.[key] ?? key}</bdi><strong>{count}</strong></div>
          <Meter value={count} total={total} kind={names ? 'error' : 'normal'} />
        </div>
      ))}
    </Group>
  );
}

function FunnelChart({ data }: { data: FunnelData }) {
  const steps = data.steps.filter(step => step.key !== 'connect_error');
  const errors = data.steps.find(step => step.key === 'connect_error')?.count ?? 0;
  return (
    <Group icon="filter" title={`Новые за ${data.days} дней · ${data.users}`}
      footer="Проценты рассчитаны от всех новых пользователей в выборке. Разница показывает изменение числа людей между соседними этапами.">
      {steps.map((step, index) => {
        const previous = steps[index - 1];
        const diff = previous ? step.count - previous.count : 0;
        const compare = previous && !['trial', 'paid'].includes(step.key);
        return (
          <div className="stat-line funnel-step" key={step.key}>
            <div>
              <span>{step.title}</span>
              <span className="stat-number">
                {compare && diff !== 0 && <small>{diff > 0 ? '+' : '−'}{Math.abs(diff)}</small>}
                <strong>{step.count}</strong>
                <span>{percent(step.count, data.users)}%</span>
              </span>
            </div>
            <Meter value={step.count} total={data.users} kind={step.key === 'connected' ? 'ok' : 'normal'} />
          </div>
        );
      })}
      {errors > 0 && (
        <div className="stat-line stat-exception">
          <div><span>Столкнулись с ошибкой</span><strong>{errors} · {percent(errors, data.users)}%</strong></div>
          <small>Часть из них могла подключить ящик позже.</small>
        </div>
      )}
    </Group>
  );
}

function AdminFunnel({ notify, onOpenUser }: { notify: Notify; onOpenUser: (id: number) => void }) {
  const [days, setDays] = useState(30);
  const [source, setSource] = useState<string | null>(null);
  const [data, setData] = useState<FunnelData | null>(null);
  // Источники за период без фильтра: чтобы чипы не пропадали при выборе
  const [sources, setSources] = useState<Record<string, number>>({});

  useEffect(() => {
    let alive = true;
    const params = new URLSearchParams({ days: String(days) });
    if (source) params.set('source', source);
    load<FunnelData>(`/funnel?${params}`, notify).then((value) => {
      if (!alive || !value) return;
      setData(value);
      setSources(value.sources);
    });
    return () => {
      alive = false;
    };
  }, [days, source, notify]);

  const current = data?.days === days && (data.source ?? null) === source;
  const users = data?.users ?? 0;

  return (
    <>
      <div className="chips period-picker" role="group" aria-label="Период">
        {[7, 30, 90].map((value) => (
          <Chip key={value} selected={days === value} onClick={() => setDays(value)}>{value} дней</Chip>
        ))}
      </div>
      {(Object.keys(sources).length > 1 || source !== null) && (
        <div className="chips">
          <Chip selected={source === null} onClick={() => setSource(null)}>Все источники</Chip>
          {source !== null && !Object.hasOwn(sources, source) && (
            <Chip selected onClick={() => setSource(null)}>{source}<span className="chip-count">0</span></Chip>
          )}
          {Object.entries(sources).map(([key, count]) => (
            <Chip key={key} selected={source === key} onClick={() => setSource(key)}><bdi>{key}</bdi><span className="chip-count">{count}</span></Chip>
          ))}
        </div>
      )}

      {!current && <MailLoading label="Загружаю…" />}
      {current && users === 0 && <p className="empty">За этот период новых пользователей нет</p>}

      {data && current && users > 0 && (
        <>
          <FunnelChart data={data} />
          <CountsGroup icon="mail" title="Какую почту выбирали" counts={data.providers} />
          <CountsGroup icon="bell" title="Ошибки подключения" counts={data.errors} names={ERROR_NAMES} />
          {data.stuck.length > 0 && (
            <Group icon="group" title={`Не подключили ящик: ${data.stuck.length}`} footer="Запустили бота больше часа назад. Нажмите, чтобы открыть карточку.">
              {data.stuck.map((user) => (
                <Row
                  key={user.userId}
                  title={user.name}
                  subtitle={[user.lastStep, user.error ? ERROR_NAMES[user.error] ?? user.error : null, user.source].filter(Boolean).join(' · ')}
                  value={when(user.startedAt)}
                  onClick={() => onOpenUser(user.userId)}
                />
              ))}
            </Group>
          )}
        </>
      )}
    </>
  );
}

// --- Система ---

interface SystemData {
  mailboxes: number;
  mailboxesOk: number;
  mailboxesError: number;
  mailboxesConnecting: number;
  forwardMailboxes: number;
  broken: { accountId: number; ownerId: number; ownerName: string; email: string; host: string; problem?: string | null }[];
  hosts: Record<string, number>;
  sentDay: number;
  sentWeek: number;
  deadWeek: number;
  queued: number;
  uptimeMillis: number;
  lastBackupAt?: number | null;
  lastBackupBytes?: number | null;
  usersBlocked: number;
}

function AdminSystem({ notify, onOpenUser }: { notify: Notify; onOpenUser: (id: number) => void }) {
  const [data, setData] = useState<SystemData | null>(null);
  const [busy, setBusy] = useState(false);

  const reload = useCallback(() => load<SystemData>('/system', notify).then((value) => value && setData(value)), [notify]);

  useEffect(() => {
    reload();
  }, [reload]);

  const backup = async () => {
    setBusy(true);
    notify('info', 'Делаю бэкап…');
    const result = await load<{ message: string }>('/backup', notify, 'POST');
    setBusy(false);
    if (result) {
      notify('ok', result.message);
      reload();
    }
  };

  if (!data) return <MailLoading label="Загружаю…" />;

  const uptimeDays = Math.floor(data.uptimeMillis / 86_400_000);
  const uptimeHours = Math.floor((data.uptimeMillis % 86_400_000) / 3_600_000);

  return (
    <>
      <div className="system-summary">
        <div className="stat-line">
          <div><span>Работающие ящики</span><strong>{data.mailboxesOk} из {data.mailboxes}</strong></div>
          <Meter total={data.mailboxes} value={data.mailboxesOk} kind="ok" />
        </div>
      </div>
      <div className="tiles tiles-3">
        <Tile icon="check" label="Работают" value={data.mailboxesOk} tone="ok" />
        <Tile icon="bell" label="С ошибкой" value={data.mailboxesError} tone={data.mailboxesError > 0 ? 'error' : undefined} />
        <Tile icon="pause" label="Ожидают" value={data.mailboxesConnecting} tone={data.mailboxesConnecting > 0 ? 'warn' : undefined} />
      </div>

      {data.broken.length > 0 && (
        <Group icon="bell" title="Ящики с ошибкой" footer="Владельцу бот уже написал. Нажмите, чтобы открыть его карточку.">
          {data.broken.map((box) => (
            <Row
              key={box.accountId}
              title={box.email}
              subtitle={[box.ownerName, box.problem].filter(Boolean).join(' · ')}
              chevron
              onClick={() => onOpenUser(box.ownerId)}
            />
          ))}
        </Group>
      )}

      <Group icon="send" title="Доставка писем">
        <Row title="За сутки" value={data.sentDay} />
        <Row title="За неделю" value={data.sentWeek} />
        <Row title="Не доставлено за неделю" value={<span className={data.deadWeek > 0 ? 'tone-text-error' : undefined}>{data.deadWeek}</span>} />
        <Row title="В очереди" value={<span className={data.queued > 0 ? 'tone-text-warn' : undefined}>{data.queued}</span>} />
        <Row title="Заблокировали бота" value={data.usersBlocked} />
      </Group>

      <CountsGroup icon="globe" title={`Почтовые серверы: ${data.mailboxes} ящиков`} counts={data.hosts} />

      <Group icon="server" title="Сервер" footer="Бэкап базы приходит файлом в чат с ботом.">
        <Row title="Без перезапуска" value={`${uptimeDays} д ${uptimeHours} ч`} />
        <Row
          title="Последний бэкап"
          subtitle={data.lastBackupBytes ? `${Math.round(data.lastBackupBytes / 1024)} КБ` : undefined}
          value={data.lastBackupAt ? when(data.lastBackupAt) : <span className="tone-text-warn">нет данных</span>}
        />
        <Row title={busy ? 'Делаю бэкап…' : 'Сделать бэкап сейчас'} accent onClick={busy ? undefined : backup} />
      </Group>
    </>
  );
}

// --- Деньги ---

interface MoneyData {
  billingEnabled: boolean;
  revenue30: number;
  revenueTotal: number;
  pro: number;
  business: number;
  trials: number;
  lifetime: number;
  subscriptions: { userId: number; name: string; plan: string; source: string; expiresAt?: number | null; recurring: boolean }[];
  payments: { userId: number; name: string; amount: number; offer: string; at: number; refunded: boolean }[];
}

const OFFER_NAMES: Record<string, string> = {
  PRO_MONTH: 'Pro, месяц',
  PRO_YEAR: 'Pro, год',
  BUSINESS_MONTH: 'Business, месяц',
  BUSINESS_YEAR: 'Business, год',
};

function AdminMoney({ notify, onOpenUser }: { notify: Notify; onOpenUser: (id: number) => void }) {
  const [data, setData] = useState<MoneyData | null>(null);
  const [plan, setPlan] = useState<'PRO' | 'BUSINESS'>('PRO');
  const [link, setLink] = useState<string | null>(null);
  // Сменили срок - старая ссылка уже не про него
  const inviteTerm = useTerm(() => setLink(null));
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    load<MoneyData>('/money', notify).then((value) => value && setData(value));
  }, [notify]);

  const createInvite = async () => {
    setBusy(true);
    const result = await load<{ message: string; link?: string | null }>('/invite', notify, 'POST', { plan, term: inviteTerm.spec });
    setBusy(false);
    if (!result) return;
    if (result.link) {
      setLink(result.link);
      notify('ok', result.message);
    } else {
      notify('error', result.message);
    }
  };

  const copy = async () => {
    if (!link) return;
    try {
      await navigator.clipboard.writeText(link);
      notify('ok', 'Ссылка скопирована');
    } catch {
      notify('info', link);
    }
  };

  if (!data) return <MailLoading label="Загружаю…" />;

  return (
    <>
      {!data.billingEnabled && <p className="field-hint">Оплата выключена (BILLING_ENABLED=false): все пользуются Pro бесплатно.</p>}
      <div className="tiles">
        <Tile icon="wallet" label="Доход за 30 дней" value={`${data.revenue30} ⭐`} note={`всего ${data.revenueTotal} ⭐`} />
        <Tile icon="star" label="Pro и Business" value={data.pro + data.business} note={`Пробный Pro · ${data.trials}`} />
      </div>

      {data.pro + data.business > 0 && (
        <div className="plan-mix">
          <div aria-hidden="true"><span style={{ width: `${100 * data.pro / (data.pro + data.business)}%` }} /></div>
          <span>Pro · {data.pro}</span><span>Business · {data.business}</span>
        </div>
      )}

      <Group icon="share" title="Ссылка-приглашение" footer="Одноразовая: кто первым откроет и нажмет «Начать», получит подписку. Если подписка уже есть, срок добавится.">
        <div className="admin-grant">
          <div className="chips plan-choice" role="group" aria-label="Тариф">
            {(['PRO', 'BUSINESS'] as const).map((value) => (
              <Chip key={value} selected={plan === value} onClick={() => { setPlan(value); setLink(null); }}>{PLAN_NAMES[value]}</Chip>
            ))}
          </div>
          {inviteTerm.picker}
          {link ? (
            <button type="button" className="tinted big admin-link" onClick={copy}>
              <Icon name="copy" size={18} /> <span className="admin-link-text">{link}</span>
            </button>
          ) : (
            <button type="button" className="primary big" disabled={busy || !inviteTerm.valid} onClick={createInvite}>
              Создать ссылку: {PLAN_NAMES[plan]} {inviteTerm.words}
            </button>
          )}
        </div>
      </Group>

      <Group className="subscriptions" icon="star" title={`Подписки: ${data.subscriptions.length}`} footer={`На пробном Pro: ${data.trials}, навсегда: ${data.lifetime}. Админы не показаны.`}>
        {data.subscriptions.length === 0 && <Row title="Действующих подписок нет" />}
        {data.subscriptions.map((item) => (
          <Row
            key={item.userId}
            title={<><bdi>{item.name}</bdi> <PlanPill plan={item.plan} trial={item.source === 'TRIAL'} /></>}
            subtitle={[SOURCE_NAMES[item.source] ?? item.source, item.recurring ? 'автопродление' : null].filter(Boolean).join(' · ')}
            value={item.expiresAt ? `до ${shortDate(item.expiresAt)}` : 'навсегда'}
            onClick={() => onOpenUser(item.userId)}
          />
        ))}
      </Group>

      {data.payments.length > 0 && (
        <Group icon="wallet" title="Последние оплаты">
          {data.payments.map((item) => (
            <Row
              key={`${item.userId}-${item.at}`}
              title={item.name}
              subtitle={`${OFFER_NAMES[item.offer] ?? item.offer}${item.refunded ? ' · возвращено' : ''}`}
              value={<span className={item.refunded ? 'admin-refunded' : undefined}>{item.amount} ⭐ · {shortDate(item.at)}</span>}
              onClick={() => onOpenUser(item.userId)}
            />
          ))}
        </Group>
      )}
    </>
  );
}

// --- Рассылка ---

const AUDIENCES: { id: string; label: string }[] = [
  { id: 'all', label: 'Все' },
  { id: 'mailbox', label: 'С ящиком' },
  { id: 'nobox', label: 'Без ящика' },
  { id: 'paid', label: 'Pro и Business' },
  { id: 'trial', label: 'Пробный Pro' },
  { id: 'free', label: 'Free' },
  { id: 'freeMailbox', label: 'Free с ящиком' },
  { id: 'pro', label: 'Pro без trial' },
  { id: 'business', label: 'Business' },
  { id: 'active7', label: 'Активны 7 дней' },
  { id: 'inactive7', label: 'Неактивны 7 дней' },
  { id: 'new7', label: 'Новые за 7 дней' },
];

interface BroadcastTemplate { id: string; name: string; text: string; button?: string | null }
interface BroadcastCampaign {
  id: string; text: string; audience: string; dueAt: number; createdAt: number;
  status: string; total: number; delivered: number; blocked: number; failed: number;
}
const CAMPAIGN_STATUS: Record<string, string> = {
  queued: 'В очереди', running: 'Отправляется', completed: 'Завершена',
  interrupted: 'Прервана', cancelled: 'Отменена', missed: 'Пропущена',
};
const dateInput = (ms: number) => {
  const d = new Date(ms);
  return new Date(ms - d.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
};
const PLAN_MESSAGES = [
  { name: 'Pro · RU', audience: 'freeMailbox:RU', text: 'Привет! Нужно получать письма сразу с нескольких адресов? В Pro можно подключить до 5 ящиков, пользоваться поиском по письмам и всеми фильтрами. Загляни в раздел «Тариф» в приложении, чтобы сравнить возможности.' },
  { name: 'Pro · EN', audience: 'freeMailbox:EN', text: 'Hi! Need to keep up with several email addresses? Pro lets you connect up to 5 mailboxes and use email search and all filters. Open the Plan section in the app to compare the options.' },
  { name: 'Business · RU', audience: 'pro:RU', text: 'Привет! Используешь Mail to Telegram для работы? В разделе «Тариф» можно сравнить Pro и Business и выбрать подходящий вариант для своих задач.' },
  { name: 'Business · EN', audience: 'pro:EN', text: 'Hi! Using Mail to Telegram for work? Open the Plan section to compare Pro and Business and choose the option that fits your workflow.' },
];

interface BroadcastInfo {
  counts: Record<string, number>;
  running: boolean;
  templates?: BroadcastTemplate[];
  history?: BroadcastCampaign[];
  channelUrl: string;
  draftId?: string | null;
  draftText?: string | null;
  preview?: {
    token: string;
    audience: string;
    button?: string | null;
    draftId?: string | null;
    plainText?: string | null;
    scheduledAt?: number | null;
  } | null;
}

interface BroadcastResult {
  message: string;
  success: boolean;
  previewToken?: string | null;
  templateButton?: string | null;
  savedTemplateId?: string | null;
}

export function AdminBroadcastScreen({ notify, onBack }: { notify: Notify; onBack: () => void }) {
  const [plain, setPlain] = useState('');
  const [info, setInfo] = useState<BroadcastInfo | null>(null);
  const [imported, setImported] = useState(false);
  const [button, setButton] = useState(false);
  const [label, setLabel] = useState('Перейти в канал Mail to Telegram');
  const [audience, setAudience] = useState('all');
  const [previewToken, setPreviewToken] = useState<string | null>(null);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);
  const [section, setSection] = useState<'compose' | 'history'>('compose');
  const [templateName, setTemplateName] = useState('');
  const [templateId, setTemplateId] = useState<string | null>(null);
  const [schedule, setSchedule] = useState('');
  const [scheduleClock, setScheduleClock] = useState(() => Date.now());
  const [language, setLanguage] = useState('');
  const [pendingCancel, setPendingCancel] = useState<string | null>(null);
  const [pendingDelete, setPendingDelete] = useState(false);

  useEffect(() => {
    let active = true;
    load<BroadcastInfo>('/broadcast', notify).then((value) => {
      if (active && value) setInfo(value);
    });
    return () => { active = false; };
  }, [notify]);

  useEffect(() => {
    if (!schedule) return;
    const timer = window.setInterval(() => setScheduleClock(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [schedule]);

  const reset = () => {
    setPreviewToken(null);
    setConfirming(false);
  };
  const resume = () => {
    const saved = info?.preview;
    if (!saved || busy || (saved.draftId && saved.draftId !== info?.draftId)) return;
    if (!saved.draftId) setPlain(saved.plainText ?? '');
    setImported(!!saved.draftId);
    const [group, lang] = saved.audience.split(':');
    setAudience(group);
    setLanguage(lang ?? '');
    setScheduleClock(Date.now());
    setSchedule(saved.scheduledAt ? dateInput(saved.scheduledAt) : '');
    setButton(!!saved.button);
    if (saved.button) setLabel(saved.button);
    setConfirming(false);
    setPreviewToken(saved.token);
  };
  const refresh = async () => {
    reset();
    setBusy(true);
    const value = await load<BroadcastInfo>('/broadcast', notify);
    setBusy(false);
    if (value) setInfo(value);
  };
  const text = imported ? info?.draftText ?? '' : plain;
  const draftId = imported ? info?.draftId : undefined;
  const counts = info?.counts ?? {};
  const selectedAudience = language ? audience + ':' + language : audience;
  const count = counts[selectedAudience] ?? 0;
  const due = schedule ? new Date(schedule).getTime() : undefined;
  const dateValid = due === undefined || (Number.isFinite(due) && due > scheduleClock && due <= scheduleClock + 30 * 86400000);
  const contentReady = !!text.trim() && (!imported || !!draftId) && (!button || !!label.trim());
  const ready = !!info?.channelUrl && !!text.trim() && (!imported || !!draftId) &&
    (!button || !!label.trim()) && !busy;
  const needsTest = !previewToken;
  const canSend = ready && dateValid && (count > 0 || due !== undefined) && !needsTest;

  const send = async (test: boolean) => {
    if (!ready || (!test && (!canSend || !confirming))) return;
    const now = Date.now();
    if (due !== undefined && (!Number.isFinite(due) || due <= now || due > now + 30 * 86400000)) {
      setScheduleClock(now);
      reset();
      notify('error', 'Укажите будущую дату в пределах 30 дней.');
      return;
    }
    setBusy(true);
    reset();
    const result = await load<BroadcastResult>('/broadcast', notify, 'POST', {
      text, audience: selectedAudience, test, draftId, scheduledAt: due,
      channelButton: button ? label.trim() : undefined,
      previewToken: test ? undefined : previewToken ?? undefined,
    });
    setBusy(false);
    if (!result) return;
    if (!result.success) {
      notify('error', result.message);
      return;
    }
    notify('ok', result.message);
    if (test) {
      setPreviewToken(result.previewToken ?? null);
      if (info) setInfo({ ...info, preview: null });
    } else {
      await refresh();
      setSection('history');
      setSchedule('');
      setTemplateId(null);
      setTemplateName('');
      setPlain('');
      setImported(false);
      setButton(false);
    }
  };

  const templateAction = async (action: string, id?: string) => {
    if (busy) return;
    setBusy(true);
    reset();
    const result = await load<BroadcastResult>('/broadcast', notify, 'POST', {
      action, templateId: id, templateName, text, draftId,
      channelButton: button ? label.trim() : undefined,
    });
    if (result?.success) {
      notify('ok', result.message);
      if (action === 'loadTemplate') {
        setImported(true);
        setPlain('');
        setButton(!!result.templateButton);
        if (result.templateButton) setLabel(result.templateButton);
        setTemplateId(id ?? null);
        setTemplateName(info?.templates?.find(t => t.id === id)?.name ?? '');
      } else if (action === 'saveTemplate') {
        setTemplateId(result.savedTemplateId ?? null);
      } else if (action === 'deleteTemplate') {
        setTemplateId(null);
        setTemplateName('');
      }
      setPendingCancel(null);
      setPendingDelete(false);
      const value = await load<BroadcastInfo>('/broadcast', notify);
      setInfo(value);
    } else if (result) notify('error', result.message);
    setBusy(false);
  };
  const selectPreset = (preset: typeof PLAN_MESSAGES[number]) => {
    reset();
    const [group, lang] = preset.audience.split(':');
    setAudience(group);
    setLanguage(lang);
    setPlain(preset.text);
    setImported(false);
    setButton(false);
    setTemplateId(null);
    setPendingDelete(false);
    setTemplateName(preset.name);
  };

  return (
    <div className="screen admin-screen">
      <ScreenHeader title="Рассылка" subtitle="Сообщение от бота в личный чат" onBack={onBack} />

      <div className="chips">
        <Chip selected={section === 'compose'} onClick={() => setSection('compose')}>Редактор</Chip>
        <Chip selected={section === 'history'} onClick={() => { setSection('history'); if (!busy) void refresh(); }}>История</Chip>
      </div>
      {section === 'history' ? <>
        <button type="button" className="tinted big" disabled={busy} onClick={refresh}>Обновить историю</button>
        {!info?.history?.length && <p className="field-hint">Новых рассылок пока нет. История до обновления не восстанавливается.</p>}
        {info?.history?.map(item => (
          <Group key={item.id} title={CAMPAIGN_STATUS[item.status] ?? item.status}
            footer={item.status === 'interrupted' ? 'Отправка не повторяется автоматически. Последнее сообщение могло быть доставлено без записи результата.' : undefined}>
            <Row title={new Date(item.dueAt).toLocaleString('ru-RU')} subtitle={item.id.slice(0, 8)} />
            <div className="broadcast-sample"><p dir="auto">{item.text}</p></div>
            <Row title="Аудитория" subtitle={(() => {
              const [group, lang] = item.audience.split(':');
              return (AUDIENCES.find(a => a.id === group)?.label ?? group) + (lang ? ' · ' + lang : '');
            })()} />
            {item.status !== 'queued' && <Row title={`Доставлено ${item.delivered} / ${item.total}`}
              subtitle={`Недоступны: ${item.blocked} · Ошибки: ${item.failed}`} />}
            {item.status === 'queued' && (pendingCancel === item.id ? <>
              <Row title="Подтвердить отмену" danger onClick={busy ? undefined : () => templateAction('cancel', item.id)} />
              <Row title="Назад" onClick={() => setPendingCancel(null)} />
            </> : <Row title="Отменить рассылку" danger onClick={() => setPendingCancel(item.id)} />)}
          </Group>
        ))}
      </> : <>
      <Group title="Шаблоны">
        <div className="admin-grant">
          <div className="chips">
            {PLAN_MESSAGES.map(preset => <Chip key={preset.name} selected={false} onClick={() => { if (!busy) selectPreset(preset); }}>{preset.name}</Chip>)}
          </div>
        </div>
        {info?.templates?.map(t => <Row key={t.id} title={t.name} subtitle={t.text.slice(0, 70)} chevron
          onClick={busy ? undefined : () => templateAction('loadTemplate', t.id)} />)}
      </Group>
      {info?.preview && !previewToken && !plain && (
        <button type="button" className="tinted big" disabled={busy} onClick={resume}>Вернуться к проверенной версии</button>
      )}
      <div className="chips">
        <Chip selected={!imported} onClick={() => { if (!busy && imported) { reset(); setImported(false); } }}>Обычный текст</Chip>
        <Chip selected={imported} onClick={() => { if (!busy && !imported) { reset(); setImported(true); } }}>Из Telegram</Chip>
      </div>
      {imported ? (
        <>
          <p className="field-hint">
            Отправьте оформленный текст в личный чат с ботом и ответьте на него командой /draft.
            Сохраняются выделения, ссылки и кастомные эмодзи. Черновик доступен сутки или до перезапуска бота.
          </p>
          <button type="button" className="tinted big" disabled={busy} onClick={refresh}>
            {draftId ? 'Обновить черновик' : 'Загрузить черновик'}
          </button>
          {draftId && <div className="broadcast-sample">
            <p dir="auto">{text}</p>
          </div>}
          {draftId && <p className="field-hint">Здесь показан только текст. Оформление проверьте в чате с ботом.</p>}
        </>
      ) : (
        <>
          <textarea className="admin-textarea" aria-label="Текст сообщения" placeholder="Текст сообщения"
            value={plain} maxLength={4000} disabled={busy}
            onChange={(event) => { setPlain(event.target.value); reset(); }} />
          <p className="field-hint">{plain.length} / 4000. Для сохранения оформления выберите «Из Telegram».</p>
          {plain.trim() && <details className="broadcast-sample">
            <summary>Предпросмотр сообщения</summary>
            <p dir="auto">{plain}</p>
          </details>}
        </>
      )}

      {info && <Group title="Сохранить шаблон">
        <div className="admin-grant">
          <label className="field">
            <span className="field-label">Название</span>
            <input maxLength={80} value={templateName} disabled={busy} onChange={event => setTemplateName(event.target.value)} />
          </label>
          <button type="button" className="tinted big" disabled={busy || !contentReady || !templateName.trim()}
            onClick={() => templateAction('saveTemplate', templateId ?? undefined)}>{templateId ? 'Обновить шаблон' : 'Сохранить шаблон'}</button>
          {templateId && <button type="button" className="tinted big" disabled={busy || !contentReady || !templateName.trim()}
            onClick={() => templateAction('saveTemplate')}>Сохранить копию</button>}
        </div>
        {templateId && (pendingDelete ? <>
          <Row title="Подтвердить удаление шаблона" danger onClick={busy ? undefined : () => templateAction('deleteTemplate', templateId)} />
          <Row title="Отмена" onClick={() => setPendingDelete(false)} />
        </> : <Row title="Удалить шаблон" danger onClick={() => setPendingDelete(true)} />)}
      </Group>}
      {info && !info.channelUrl && <p className="field-hint">Для отправки обновите сервер до версии 1.8.</p>}
      <Group>
        <SwitchRow icon="send" iconBg="#2F6FB5" title="Кнопка канала" subtitle={info?.channelUrl}
          checked={button} disabled={busy} onChange={(value) => { setButton(value); reset(); }} />
        {button && <div className="admin-grant">
          <label className="field">
            <span className="field-label">Подпись кнопки</span>
            <input maxLength={64} value={label} disabled={busy} onChange={(event) => { setLabel(event.target.value); reset(); }} />
          </label>
          {label.trim() && info?.channelUrl && (
            <button type="button" className="tinted big" onClick={() => openTelegramLink(info.channelUrl)}>{label.trim()} ↗</button>
          )}
        </div>}
      </Group>

      <Group icon="group" title="Кому">
        <div className="admin-grant">
          <div className="chips">
            {[['', 'Все языки'], ['RU', 'Русский'], ['EN', 'English']].map(([value, name]) =>
              <Chip key={value} selected={language === value} onClick={() => { if (!busy) { setLanguage(value); reset(); } }}>{name}</Chip>)}
          </div>
        </div>
        <div className="admin-grant">
          <div className="chips">
            {AUDIENCES.map((item) => (
              <Chip key={item.id} selected={audience === item.id}
                onClick={() => { if (!busy && item.id !== audience) { setAudience(item.id); reset(); } }}>
                {item.label}{counts[language ? item.id + ':' + language : item.id] !== undefined && <span className="chip-count">{counts[language ? item.id + ':' + language : item.id]}</span>}
              </Chip>
            ))}
          </div>
        </div>
      </Group>

      <Group title="Время отправки" footer="Время устройства. Получатели определяются в момент отправки. Отложить можно не более чем на 30 дней.">
        <div className="admin-grant">
          <label className="field">
            <span className="field-label">Оставьте пустым для отправки сейчас</span>
            <input type="datetime-local" value={schedule} disabled={busy} onChange={event => { setScheduleClock(Date.now()); setSchedule(event.target.value); reset(); }} />
          </label>
          {schedule && <button type="button" className="tinted big" disabled={busy} onClick={() => { setSchedule(''); reset(); }}>Отправить сейчас</button>}
          {!dateValid && <p className="field-hint">Укажите будущую дату в пределах 30 дней.</p>}
        </div>
      </Group>
      {info?.running && <p className="field-hint">Идёт рассылка. Итог придёт в чат с ботом.</p>}
      {(!info || info.running) && <button className="tinted big" type="button" disabled={busy} onClick={refresh}>Обновить данные</button>}
      <button type="button" className="tinted big" disabled={!ready || !dateValid} onClick={() => send(true)}>
        Отправить себе для проверки
      </button>
      {previewToken && <p className="field-hint">Тест отправлен. Проверьте его в чате с ботом перед подтверждением. Проверка действует час.</p>}
      {needsTest && ready && <p className="field-hint">Сначала отправьте эту версию себе.</p>}

      <Group footer={confirming ? `Сообщение получат около ${count} чел. (на текущий момент). Отменить можно до начала отправки.` : 'Заблокировавшие бота не получат сообщение. Итог придёт в чат.'}>
        {confirming && canSend ? (
          <>
            <Row title={due ? "Да, запланировать" : `Да, отправить ${count} чел.`} danger onClick={() => send(false)} />
            <Row title="Отмена" accent onClick={() => setConfirming(false)} />
          </>
        ) : (
          <Row title={due ? `Запланировать · сейчас ${count} чел.` : `Отправить ${count} чел.`} accent onClick={canSend ? () => setConfirming(true) : undefined} />
        )}
      </Group>
      </>}
    </div>
  );
}
