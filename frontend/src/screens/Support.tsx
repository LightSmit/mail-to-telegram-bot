import { useEffect, useState } from 'react'
import { request, errorText } from '../api'
import { lang } from '../i18n'
import { Group, Row, Chip, ScreenHeader } from '../ui'
import { MailLoading } from '../MailLoading'
import type { Notify } from '../types'
import '../support.css'

type Ticket = {
  id: number; userId: number; payment: boolean; english: boolean;
  status: string; createdAt: number; updatedAt: number; preview: string;
};
type Message = { id: number; admin: boolean; text: string; at: number; delivery: string };
type Thread = { ticket: Ticket; messages: Message[] };
type Result = { id: number; delivery: string };
const date = (value: number) => new Date(value).toLocaleString();

export function SupportScreen({ admin = false, notify, onBack }: { admin?: boolean; notify: Notify; onBack?: () => void }) {
  const ru = admin || lang === 'ru';
  const tr = (r: string, e: string) => ru ? r : e;
  const [filter, setFilter] = useState('all');
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [page, setPage] = useState(0);
  const [selected, setSelected] = useState<number | null>(null);
  const [creating, setCreating] = useState(false);
  const [payment, setPayment] = useState(false);
  const [body, setBody] = useState('');
  const [busy, setBusy] = useState(false);
  const [revision, refresh] = useState(0);
  const [list, setList] = useState<{ key: string; data: Ticket[] | null } | null>(null);
  const [thread, setThread] = useState<{ id: number; revision: number; data: Thread | null } | null>(null);
  const key = [filter, query, page, revision, admin].join(':');
  const suffix = admin ? '?admin=1' : '?admin=0';
  const base = '/support/tickets';
  const status = (value: string) => value === 'closed' ? tr('Закрыто', 'Closed') :
    value === 'waiting_admin' ? tr('Ждёт поддержки', 'Awaiting support') : tr('Ждёт пользователя', 'Awaiting user');
  const topic = (isPayment: boolean) => isPayment ? tr('Оплата', 'Payment') : tr('Вопрос', 'Question');

  useEffect(() => {
    if (selected !== null || creating) return;
    let active = true;
    const url = '/support/tickets' + (admin ? '?admin=1' : '?admin=0') + '&status=' + filter + '&q=' + encodeURIComponent(query) + '&offset=' + page * 50;
    void (async () => {
      try {
        const response = await request(url);
        const data = response.ok ? await response.json() as Ticket[] : null;
        if (active) setList({ key, data });
      } catch {
        if (active) setList({ key, data: null });
      }
    })();
    return () => { active = false; };
  }, [key, admin, filter, query, page, selected, creating]);

  useEffect(() => {
    if (selected === null) return;
    let active = true;
    void (async () => {
      try {
        const response = await request('/support/tickets/' + selected + (admin ? '?admin=1' : '?admin=0'));
        const data = response.ok ? await response.json() as Thread : null;
        if (active) setThread({ id: selected, revision, data });
      } catch {
        if (active) setThread({ id: selected, revision, data: null });
      }
    })();
    return () => { active = false; };
  }, [selected, revision, admin]);

  const reload = () => refresh(v => v + 1);
  const back = () => { setSelected(null); setCreating(false); setBody(''); reload(); };
  const submit = async () => {
    if (busy || !body.trim() || body.length > 3400) return;
    setBusy(true);
    try {
      const response = await request(creating ? base + suffix : base + '/' + selected + '/reply' + suffix, 'POST', { text: body.trim(), payment });
      if (!response.ok) {
        notify('error', await errorText(response, tr('Не удалось отправить. Проверьте статус обращения и лимит.', 'Unable to send. Check ticket status and rate limit.')));
        return;
      }
      const result = await response.json() as Result;
      setBody('');
      setCreating(false);
      setSelected(result.id);
      reload();
      notify(result.delivery === 'sent' ? 'ok' : 'error', result.delivery === 'sent' ?
        tr('Сообщение отправлено', 'Message sent') : tr('Сохранено. Доставка в чат не подтверждена.', 'Saved. Chat delivery not confirmed.'));
    } catch {
      notify('error', tr('Ответ сервера не получен. Обновите историю перед повтором.', 'No server response. Refresh history before retrying.'));
    } finally { setBusy(false); }
  };
  const changeStatus = async (reopen: boolean) => {
    if (busy) return;
    setBusy(true);
    try {
      const response = await request(base + '/' + selected + '/status/' + (reopen ? 'reopen' : 'close') + suffix, 'POST');
      if (!response.ok) notify('error', await errorText(response, tr('Не удалось изменить статус', 'Could not change status')));
      else reload();
    } catch { notify('error', tr('Нет связи с сервером', 'Cannot reach server')); }
    finally { setBusy(false); }
  };

  const current = thread !== null && thread.id === selected && thread.revision === revision;
  const data = current ? thread?.data : null;
  const items = list?.key === key ? list.data : null;
  const composer = (
    <Group footer={tr('Не отправляйте пароли и одноразовые коды.', 'Never send passwords or one-time codes.')}>
      <div className="support-editor">
        <textarea value={body} onChange={e => setBody(e.target.value)} maxLength={3400} rows={5}
          placeholder={tr('Ваше сообщение', 'Your message')} aria-label={tr('Ваше сообщение', 'Your message')} disabled={busy} />
        <span className="support-muted">{body.length} / 3400</span>
        <button type="button" className="support-button" disabled={busy || !body.trim()} onClick={() => void submit()}>
          {busy ? tr('Отправка…', 'Sending…') : tr('Отправить', 'Send')}
        </button>
      </div>
    </Group>
  );

  const content = creating ? <>
    <Group title={tr('Новое обращение', 'New ticket')}>
      <Row accent title={tr('Назад к обращениям', 'Back to tickets')} onClick={busy ? undefined : back} />
      <div className="support-chips">
        <Chip selected={!payment} onClick={() => setPayment(false)}>{topic(false)}</Chip>
        <Chip selected={payment} onClick={() => setPayment(true)}>{topic(true)}</Chip>
      </div>
    </Group>
    {composer}
  </> : selected !== null ? <>
    <Group>
      <Row accent title={tr('Назад к обращениям', 'Back to tickets')} onClick={busy ? undefined : back} />
      <Row accent title={tr('Обновить', 'Refresh')} onClick={busy ? undefined : reload} />
    </Group>
    {!current ? <MailLoading label={tr('Загрузка…', 'Loading…')} /> : !data ?
      <Group><Row title={tr('Обращение недоступно', 'Ticket unavailable')} /></Group> : <>
        <Group title={'#' + data.ticket.id + ' · ' + topic(data.ticket.payment)}>
          <Row title={status(data.ticket.status)} subtitle={tr('Создано: ', 'Created: ') + date(data.ticket.createdAt)} />
          <Row title={tr('Последнее изменение', 'Last update')} value={date(data.ticket.updatedAt)} />
          {admin && <Row title={'Telegram ID ' + data.ticket.userId} value={data.ticket.english ? 'EN' : 'RU'} />}
        </Group>
        <div className="support-messages">
          {data.messages.map(message => <article key={message.id} className={'support-message' + (message.admin === admin ? ' own' : '')}>
            <div className="support-muted">{message.admin ? tr('Поддержка', 'Support') : tr('Пользователь', 'User')} · {date(message.at)}</div>
            <div className="support-text">{message.text}</div>
            {message.delivery !== 'sent' && <div className="support-muted">{tr('Доставка уведомления не подтверждена', 'Notification delivery not confirmed')}</div>}
          </article>)}
        </div>
        {data.ticket.status !== 'closed' && composer}
        {(data.ticket.status !== 'closed' || admin) && <Group>
          {data.ticket.status !== 'closed' ?
            <Row danger title={tr('Закрыть обращение', 'Close ticket')} onClick={busy ? undefined : () => {
              if (window.confirm(tr('Закрыть обращение?', 'Close this ticket?'))) void changeStatus(false);
            }} /> :
            admin ? <Row accent title="Открыть повторно" onClick={busy ? undefined : () => void changeStatus(true)} /> : null}
        </Group>}
      </>}
  </> : <>
    {!admin && <Group><Row accent title={tr('Новое обращение', 'New ticket')} onClick={() => { setCreating(true); setPayment(false); setBody(''); }} /></Group>}
    <div className="support-chips">
      {[['all', tr('Все', 'All')], ['open', tr('Открытые', 'Open')], ['closed', tr('Закрытые', 'Closed')]].map(([id, label]) =>
        <Chip key={id} selected={filter === id} onClick={() => { setFilter(id); setPage(0); }}>{label}</Chip>)}
    </div>
    {admin && <form className="support-search" onSubmit={e => { e.preventDefault(); setQuery(search.trim()); setPage(0); }}>
      <input value={search} onChange={e => setSearch(e.target.value)} placeholder="Номер обращения или Telegram ID" aria-label="Поиск по номеру или ID" />
      <button type="submit" className="support-button">Найти</button>
    </form>}
    <Group><Row accent title={tr('Обновить', 'Refresh')} onClick={reload} /></Group>
    {list?.key !== key ? <MailLoading label={tr('Загрузка…', 'Loading…')} /> : !items ?
      <Group><Row title={tr('Не удалось загрузить обращения', 'Could not load tickets')} /></Group> :
      items.length === 0 ? <Group><Row title={tr('Обращений нет', 'No tickets')} /></Group> :
      <Group>{items.slice(0, 50).map(ticket => <Row key={ticket.id}
        title={'#' + ticket.id + ' · ' + topic(ticket.payment) + ' · ' + status(ticket.status)}
        subtitle={<>{admin && ('ID ' + ticket.userId + ' · ')}{date(ticket.updatedAt)}<br />{ticket.preview}</>}
        chevron onClick={() => { setSelected(ticket.id); setBody(''); reload(); }} />)}</Group>}
    {(page > 0 || (items?.length ?? 0) > 50) && <div className="support-chips">
      {page > 0 && <button className="support-button" onClick={() => setPage(v => v - 1)}>{tr('Назад', 'Previous')}</button>}
      {(items?.length ?? 0) > 50 && <button className="support-button" onClick={() => setPage(v => v + 1)}>{tr('Далее', 'Next')}</button>}
    </div>}
  </>;
  return admin ? <div className="support-screen">{content}</div> :
    <div className="screen support-screen"><ScreenHeader large title={tr('Мои обращения', 'My tickets')} onBack={onBack} />{content}</div>;
}
