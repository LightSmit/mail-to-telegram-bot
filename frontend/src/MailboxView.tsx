import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { formatListDate, MAIL_TIMEOUT_MS, readError, setStar, type Folder } from './mailUtils'
import { absoluteServerUrl, type Request } from './api'
import { lang, t } from './i18n'
import { ChoiceMenu } from './ChoiceMenu'
import { MailLoading } from './MailLoading'
import { MailHtml, MailText } from './MailHtml'
import { downloadFile, pdfPreviewSupported, shareMessage, showBackButton } from './telegram'
import { Avatar, Icon } from './ui'
import { ContextButton } from './ContextButton'
import { openLabel } from './contextLabels'

type Sort = 'new' | 'old' | 'sender';

export interface MailItem {
  uid: number;
  fromName: string;
  fromAddress?: string | null;
  to: string;
  subject: string;
  date?: number | null;
  seen: boolean;
  hasAttachments: boolean;
  // Отмечено звездочкой в приложении
  starred?: boolean;
}

export function MailPreview({ item, sent = false }: { item: MailItem; sent?: boolean }) {
  const name = sent ? item.to || '—' : displaySender(item.fromName);
  return (
    <>
      <Avatar text={name} size={36} />
      <span className="mail-summary">
        <span className="mail-row-top">
          <span className="mail-from">{sent && t.toPrefix}<bdi>{name}</bdi></span>
          {item.hasAttachments && (
            <span className="mail-clip" role="img" aria-label={t.hasAttachments}><Icon name="clip" size={15} /></span>
          )}
          <span className="mail-date">{formatListDate(item.date)}</span>
        </span>
        <span className="mail-subject" dir="auto">{displaySubject(item.subject)}</span>
      </span>
    </>
  );
}

interface MailPage {
  uidValidity: number;
  total: number;
  items: MailItem[];
  hasMore: boolean;
  // Free: показаны только последние письма
  limited?: boolean;
  // Поиск идет пачками: продолжить с курсора; сколько писем просмотрено из скольких
  nextCursor?: number | null;
  scanned?: number;
  folderSize?: number;
  // Быстрый результат поиска силами почты: следом сразу идет перебор по части слова
  serverPhase?: boolean;
}

const ru = lang === 'ru';
const reasons: Record<string, string> = {
  BRAND: ru ? 'Для указанного сервиса у отправителя необычный домен.' : 'The sender domain is unusual for the named service.',
  SENDER: ru ? 'Домен в имени отличается от адреса отправителя.' : 'The name and address show different domains.',
  DOMAIN: ru ? 'В одной части домена смешаны кириллица и латиница.' : 'A domain label mixes Cyrillic and Latin letters.',
  TARGET: ru ? 'Адрес в тексте ссылки отличается от сайта, куда она ведёт.' : 'A link points to a different domain than its label.',
  USERINFO: ru ? 'В ссылке есть данные перед знаком @. Сайт указан после него.' : 'A URL includes data before @. The host comes after it.',
  NUMERIC: ru ? 'Ссылка ведёт на числовой IP-адрес.' : 'A link points to a numeric IP address.',
};

function MailWarning({ risks }: { risks?: string[] }) {
  if (!risks?.length) return null;
  return <aside className="mail-risk" role="note">
    <strong>{ru ? '⚠ Возможен фишинг' : '⚠ Possible phishing'}</strong>
    <ul>{risks.map(key => <li key={key}>{reasons[key] ?? key}</li>)}</ul>
    <span>{ru ? 'Проверьте отправителя. Если сомневаетесь, откройте сайт сервиса вручную.' : 'Check the sender. If unsure, go to the service directly.'}</span>
  </aside>;
}

interface MailMessage {
  uid: number;
  from: string;
  to: string;
  cc: string;
  subject: string;
  date?: number | null;
  body?: string | null;
  attachments: string[];
  seen: boolean;
  starred?: boolean;
  // Очищенный HTML письма (вид с оформлением)
  html?: string | null;
  risks?: string[];
  hideChatActions?: boolean;
}

// Вложение, готовое к скачиванию: ссылка живет 15 минут
interface MailFile {
  index: number;
  name: string;
  type: string;
  size: number;
  url: string;
}

function previewKind(file: MailFile): 'image' | 'pdf' | null {
  const type = file.type.toLowerCase();
  if (/^image\/(png|jpe?g|gif|webp|bmp|heic|heif)/.test(type) || /\.(png|jpe?g|gif|webp|bmp)$/i.test(file.name)) return 'image';
  if ((type.startsWith('application/pdf') || /\.pdf$/i.test(file.name)) && pdfPreviewSupported) return 'pdf';
  return null;
}

function fileIcon(name: string): string {
  if (/\.(png|jpe?g|gif|webp|bmp|heic|heif)$/i.test(name)) return '🖼';
  if (/\.pdf$/i.test(name)) return '📄';
  return '📎';
}

/** Просмотр картинки или PDF поверх письма, с кнопками скачать и поделиться. */
function FileViewer({ file, kind, onClose, onDownload, onShare }: {
  file: MailFile;
  kind: 'image' | 'pdf';
  onClose: () => void;
  onDownload: () => void;
  onShare: () => void;
}) {
  const src = `${absoluteServerUrl(file.url)}?inline=1`;
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  return (
    <div className="file-viewer" role="dialog" aria-modal="true" aria-label={file.name}>
      <div className="file-viewer-bar">
        <button type="button" className="icon-button" aria-label={t.close} onClick={onClose}><Icon name="close" size={22} /></button>
        <span className="file-viewer-name">{file.name}</span>
        <button type="button" className="icon-button" aria-label={t.download} onClick={onDownload}><Icon name="download" size={22} /></button>
        <button type="button" className="icon-button" aria-label={t.share} onClick={onShare}><Icon name="share" size={22} /></button>
      </div>
      <div className="file-viewer-body">
        {failed && <p className="empty">{t.previewFailed}</p>}
        {!failed && kind === 'image' && <img src={src} alt={file.name} onError={() => setFailed(true)} />}
        {!failed && kind === 'pdf' && <iframe src={src} title={file.name} />}
      </div>
    </div>
  );
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${Math.round(bytes / 1024)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}

interface Props {
  account: { id: number; name: string; email: string };
  request: Request;
  // Тариф Free: только последние входящие, без поиска и "Отправленных"
  limited?: boolean;
  onUpgrade?: () => void;
  onClose: () => void;
  // Открыть сразу с поиском (переход из поиска по всем ящикам)
  initialQuery?: string;
}

const PAGE_SIZE = 30;
const FREE_PAGE_SIZE = 20;
export function StarButton({ starred, onClick, disabled }: { starred: boolean; onClick: () => void; disabled?: boolean }) {
  return (
    <button
      type="button"
      className={starred ? 'star-button on' : 'star-button'}
      aria-pressed={starred}
      aria-label={starred ? t.starRemove : t.starAdd}
      title={starred ? t.starRemove : t.starAdd}
      disabled={disabled}
      onClick={onClick}
    >
      <Icon name="star" size={20} />
    </button>
  );
}

// Сервер ставит служебные заглушки вместо пустой темы и отправителя
const displaySubject = (subject: string) => (!subject || subject === '(no subject)' ? t.noSubject : subject);
const displaySender = (from: string) => (!from || from === '(sender unknown)' ? t.unknownSender : from);

// Only format a single, unambiguous display name and address. Preserve lists verbatim.
function singleContact(value: string) {
  const match = /^([^<>@]+)<([^<>\s@,;]+@[^<>\s@,;]+)>$/u.exec(value.trim())
  if (!match) return null
  const name = match[1].trim().replace(/^"([^"]+)"$/u, '$1')
  if (!name || name.includes('"')) return null
  return { name, address: match[2] }
}

function ContactLine({ value }: { value: string }) {
  const contact = singleContact(value)
  if (!contact) return <bdi>{value}</bdi>
  return (
    <>
      <bdi className="contact-name">{contact.name}</bdi>
      <bdi className="contact-address" dir="ltr">{contact.address}</bdi>
    </>
  )
}

function formatFullDate(millis?: number | null): string {
  if (!millis) return '';
  return new Date(millis).toLocaleString(t.locale, {
    day: 'numeric', month: 'long', year: 'numeric', hour: '2-digit', minute: '2-digit',
  });
}

function LetterHeader({ message }: { message: MailMessage }) {
  const from = displaySender(message.from)
  const contact = singleContact(from)
  const name = contact?.name || from.split('@')[0]
  const initials = name.match(/(?:^|\s)[\p{L}\p{N}]/gu)?.slice(0, 2).join('').replace(/\s/g, '').toUpperCase() || '@'
  const recipient = message.to || '—'
  const date = formatFullDate(message.date)
  const details = lang === 'ru' ? 'Подробности письма' : 'Message details'
  return <div className="letter-head">
    <div className="letter-sender">
      <span className="letter-avatar" aria-hidden="true">{initials}</span>
      <span className="letter-contact">
        <span className="letter-caption">{t.metaFrom}</span>
        <ContactLine value={from} />
      </span>
    </div>
    <details>
      <summary title={details}>
        <span className="letter-recipient">{t.metaTo} · <bdi>{singleContact(recipient)?.address ?? recipient}</bdi></span>
        {message.cc && <span className="letter-copy">{t.metaCc}</span>}
        <span className="letter-time">{formatListDate(message.date)}</span>
        <span className="letter-more"><span className="letter-hint">{details}</span><Icon name="chevron-right" size={16} /></span>
      </summary>
      <dl className="message-meta">
        <dt>{t.metaTo}</dt><dd><ContactLine value={recipient} /></dd>
        {message.cc && <><dt>{t.metaCc}</dt><dd><ContactLine value={message.cc} /></dd></>}
        {date && <><dt>{t.metaDate}</dt><dd>{date}</dd></>}
      </dl>
    </details>
  </div>
}

export function MailboxView({ account, request, limited = false, onUpgrade, onClose, initialQuery = '' }: Props) {
  const [selection, setSelection] = useState<Set<number> | null>(null);
  const [bulkBusy, setBulkBusy] = useState(false);
  const bulkLock = useRef(false);
  const mutationLock = useRef(false);
  const [mutationBusy, setMutationBusy] = useState(false);
  const beginMutation = () => {
    if (mutationLock.current || bulkLock.current || loading) return false;
    mutationLock.current = true;
    setMutationBusy(true);
    return true;
  };
  const endMutation = () => { mutationLock.current = false; setMutationBusy(false); };
  const [folder, setFolder] = useState<Folder>('inbox');
  const [queryInput, setQueryInput] = useState(limited ? '' : initialQuery);
  const [query, setQuery] = useState(limited ? '' : initialQuery);
  const [unreadOnly, setUnreadOnly] = useState(false);
  const [starredOnly, setStarredOnly] = useState(false);
  const [starError, setStarError] = useState<string | null>(null);
  const [withAttachments, setWithAttachments] = useState(false);
  const [sort, setSort] = useState<Sort>('new');

  const [items, setItems] = useState<MailItem[]>([]);
  const [uidValidity, setUidValidity] = useState<number | null>(null);
  const [total, setTotal] = useState(0);
  const [hasMore, setHasMore] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [openUid, setOpenUid] = useState<number | null>(null);
  const [pageLimited, setPageLimited] = useState(false);
  // Поиск: откуда продолжить и сколько писем просмотрено
  const [nextCursor, setNextCursor] = useState<number | null>(null);
  const [scan, setScan] = useState<{ scanned: number; size: number } | null>(null);

  // Ответ на устаревший запрос (сменили папку или поиск) не должен затирать новый
  const requestId = useRef(0);
  // Уже показанные письма: ответ дописывается к ним (setItems применяется не сразу)
  const shown = useRef<MailItem[]>([]);

  // cursor - продолжение поиска. Пока найдено меньше страницы, поиск продолжается сам
  const fetchPage = (offset: number, cursor: number | undefined, id: number): Promise<void> => {
    const params = new URLSearchParams({ folder, offset: String(offset), limit: String(limited ? FREE_PAGE_SIZE : PAGE_SIZE) });
    if (query) params.set('q', query);
    if (query && cursor) params.set('cursor', String(cursor));
    if (unreadOnly) params.set('unread', 'true');
    if (starredOnly) params.set('starred', 'true');

    return request(`/accounts/${account.id}/messages?${params}`, 'GET', undefined, MAIL_TIMEOUT_MS)
      .then(async (response) => {
        if (id !== requestId.current) return;
        if (!response.ok) {
          const message = await readError(response, t.loadEmailsFailed);
          if (id === requestId.current) setError(message);
          return;
        }
        const page: MailPage = await response.json();
        if (id !== requestId.current) return;
        setUidValidity(page.uidValidity);
        setHasMore(page.hasMore);
        setPageLimited(page.limited === true);
        setNextCursor(page.nextCursor ?? null);
        setScan(query && page.folderSize ? { scanned: page.scanned ?? 0, size: page.folderSize } : null);
        const current = offset === 0 && !cursor ? [] : shown.current;
        const known = new Set(current.map((item) => item.uid));
        const merged = [...current, ...page.items.filter((item) => !known.has(item.uid))];
        if (query) merged.sort((a, b) => (b.date ?? 0) - (a.date ?? 0));
        shown.current = merged;
        setItems(merged);
        if (query) {
          setTotal(merged.length);
          if (page.nextCursor && (page.serverPhase || merged.length === current.length)) {
            return fetchPage(offset, page.nextCursor, id);
          }
        } else {
          setTotal(page.total);
        }
      })
      .catch(() => {
        if (id === requestId.current) setError(t.mailServerTimeout);
      })
      .finally(() => {
        if (id === requestId.current) setLoading(false);
      });
  };

  const load = (offset: number, cursor?: number) => {
    const id = ++requestId.current;
    setLoading(true);
    setError(null);
    return fetchPage(offset, cursor, id);
  };

  const resetList = useCallback(() => {
    // Сразу инвалидируем предыдущий запрос при смене параметров.
    ++requestId.current;
    setSelection(null);
    shown.current = [];
    setItems([]);
    setUidValidity(null);
    setTotal(0);
    setHasMore(false);
    setPageLimited(false);
    setScan(null);
    setNextCursor(null);
    setOpenUid(null);
    setError(null);
    setStarError(null);
    setLoading(true);
  }, [setLoading]);

  const changeFolder = (value: Folder) => {
    if (value === folder) return;
    resetList();
    setFolder(value);
  };

  // Новая папка, поиск или фильтр - запрос с начала.
  useEffect(() => {
    const id = ++requestId.current;
    void fetchPage(0, undefined, id);
    return () => { requestId.current += 1; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [folder, query, unreadOnly, starredOnly]);

  // Поиск запускается, когда пользователь перестал печатать.
  useEffect(() => {
    const next = queryInput.trim();
    if (next === query || mutationBusy || bulkBusy) return;
    const timer = setTimeout(() => {
      if (mutationLock.current || bulkLock.current) return;
      resetList();
      setQuery(next);
    }, 600);
    return () => clearTimeout(timer);
  }, [queryInput, query, resetList, mutationBusy, bulkBusy]);

  // Системная кнопка «Назад»: из письма - к списку, из списка - к ящикам
  useEffect(() => showBackButton(() => { if (mutationLock.current || bulkLock.current) return; if (selection !== null) setSelection(null); else if (openUid !== null) setOpenUid(null); else onClose(); }), [openUid, onClose, selection]);

  const visible = useMemo(() => {
    const filtered = withAttachments ? items.filter((item) => item.hasAttachments) : items;
    const sorted = [...filtered];
    if (sort === 'old') sorted.sort((a, b) => (a.date ?? 0) - (b.date ?? 0));
    else if (sort === 'sender') sorted.sort((a, b) => a.fromName.localeCompare(b.fromName, t.locale));
    else sorted.sort((a, b) => (b.date ?? 0) - (a.date ?? 0));
    return sorted;
  }, [items, withAttachments, sort]);

  const updateLocally = (uid: number, patch: Partial<MailItem>) => {
    const next = (list: MailItem[]) => list.map((item) => (item.uid === uid ? { ...item, ...patch } : item));
    shown.current = next(shown.current);
    setItems(next);
  };

  const toggleRead = async (item: MailItem) => {
    if (uidValidity === null || folder !== 'inbox' || !beginMutation()) return;
    const id = requestId.current;
    const seen = !(shown.current.find(current => current.uid === item.uid) ?? item).seen;
    setStarError(null);
    try {
      const response = await request(`/accounts/${account.id}/messages/${item.uid}/${seen ? 'read' : 'unread'}?folder=${folder}&v=${uidValidity}`, 'POST');
      if (id !== requestId.current) return;
      if (response.ok) updateLocally(item.uid, { seen });
      else {
        const message = await readError(response, seen ? t.markReadFailed : t.markUnreadFailed);
        if (id === requestId.current) setStarError(message);
      }
    } catch { if (id === requestId.current) setStarError(t.noServer); }
    finally { endMutation(); }
  };

  // Звездочка из списка: сразу меняем на экране, при ошибке возвращаем
  const toggleStar = async (item: MailItem) => {
    if (uidValidity === null || !beginMutation()) return;
    const id = requestId.current;
    const value = !(shown.current.find(current => current.uid === item.uid) ?? item).starred;
    setStarError(null);
    try {
      const ok = await setStar(request, account.id, folder, uidValidity, item.uid, value);
      if (id !== requestId.current) return;
      if (ok) updateLocally(item.uid, { starred: value });
      else setStarError(t.starFailed);
    } catch { if (id === requestId.current) setStarError(t.starFailed); }
    finally { endMutation(); }
  };

  const selected = visible.filter(item => selection?.has(item.uid));
  const choose = (uid: number) => setSelection(current => {
    const next = new Set(current ?? []);
    if (next.has(uid)) next.delete(uid); else next.add(uid);
    return next;
  });
  const bulk = async (field: 'seen' | 'starred', value: boolean) => {
    if (mutationLock.current || bulkLock.current || loading || uidValidity === null || !selected.length || (field === 'seen' && folder !== 'inbox')) return;
    bulkLock.current = true;
    setBulkBusy(true);
    setStarError(null);
    const id = requestId.current;
    const failed = new Set<number>();
    try {
      for (const item of selected) {
        if (id !== requestId.current) break;
        let ok = false;
        try {
          ok = field === 'starred'
            ? await setStar(request, account.id, folder, uidValidity, item.uid, value)
            : (await request(`/accounts/${account.id}/messages/${item.uid}/${value ? 'read' : 'unread'}?folder=${folder}&v=${uidValidity}`, 'POST')).ok;
        } catch { /* Keep failed messages selected for retry. */ }
        if (id !== requestId.current) break;
        if (ok) updateLocally(item.uid, { [field]: value }); else failed.add(item.uid);
      }
      if (id === requestId.current) {
        setSelection(failed.size ? failed : null);
        if (failed.size) setStarError((ru ? 'Не удалось изменить писем: ' : 'Messages not updated: ') + failed.size);
      }
    } finally { bulkLock.current = false; setBulkBusy(false); }
  };

  if (openUid !== null && uidValidity !== null) {
    return (
      <MessageView
        accountId={account.id}
        folder={folder}
        uid={openUid}
        uidValidity={uidValidity}
        request={request}
        onBack={() => setOpenUid(null)}
        onChanged={(patch) => updateLocally(openUid, patch)}
      />
    );
  }

  return (
    <div className="mail-view">
      <div className="mail-head">
        <button type="button" className="link-button back" disabled={mutationBusy || bulkBusy} onClick={() => selection !== null ? setSelection(null) : onClose()}>{t.backToMailboxes}</button>
        <div className="mail-title">
          <span className="mailbox-name">{account.name !== account.email ? account.name : account.email}</span>
          {account.name !== account.email && <span className="mailbox-address">{account.email}</span>}
        </div>
      </div>

      <div className="segmented" role="tablist">
        <button type="button" role="tab" aria-selected={folder === 'inbox'} disabled={mutationBusy || bulkBusy} onClick={() => changeFolder('inbox')}>{t.inbox}</button>
        <button type="button" role="tab" aria-selected={folder === 'sent'} disabled={limited || mutationBusy || bulkBusy} onClick={() => changeFolder('sent')}>
          {t.sent}{limited && <span className="pro-badge">{t.proBadge}</span>}
        </button>
      </div>

      <label className="search-field">
        <Icon name="search" size={18} />
        <input
          type="search"
          placeholder={limited ? t.proSearchPlaceholder : t.searchPlaceholder}
          aria-label={limited ? t.proSearchPlaceholder : t.searchPlaceholder}
          disabled={limited || mutationBusy || bulkBusy}
          value={queryInput}
          onChange={(e) => setQueryInput(e.target.value)}
        />
      </label>

      <div className="chips">
        <button type="button" className="chip" aria-pressed={unreadOnly} disabled={limited || mutationBusy || bulkBusy} onClick={() => { resetList(); setUnreadOnly((value) => !value); }}>
          {t.unread}{limited && <span className="pro-badge">{t.proBadge}</span>}
        </button>
        <button type="button" className="chip" aria-pressed={starredOnly} disabled={limited || mutationBusy || bulkBusy} onClick={() => { resetList(); setStarredOnly((value) => !value); }}>
          {t.starredChip}{limited && <span className="pro-badge">{t.proBadge}</span>}
        </button>
        <button type="button" className="chip" aria-pressed={withAttachments} disabled={mutationBusy || bulkBusy} onClick={() => { setSelection(null); setWithAttachments((value) => !value); }}>
          {t.withAttachments}
        </button>
        <ChoiceMenu<Sort> className="chip-select" value={sort} onChange={setSort} label={t.sortLabel}
          options={[{ value: 'new', label: t.sortNew }, { value: 'old', label: t.sortOld }, { value: 'sender', label: t.sortSender }]} />
      </div>

      {query && (
        <p className="field-hint search-hint">
          {t.searchHint}
          {scan && ` ${t.searchScanned(scan.scanned, scan.size)}`}
        </p>
      )}

      {starredOnly && <p className="field-hint search-hint">{t.starredHint}</p>}

      {error && <div className="notice notice-error state-error" role="alert"><span>{error}</span><button type="button" className="tinted" disabled={loading} onClick={() => load(0)}>{ru ? 'Повторить' : 'Retry'}</button></div>}
      {starError && <div className="notice notice-error">{starError}</div>}

      {!error && loading && items.length === 0 && (
        <MailLoading label={query ? t.searching : t.loadingEmails} />
      )}
      {!error && (!loading || items.length > 0) && (
        <p className="mail-count">
          {starredOnly
              ? t.starredCount(total)
              : query || unreadOnly
                ? t.found(total)
                : t.inFolder(total)}
          {withAttachments && items.length > 0 && t.attachmentsAmongLoaded(visible.length)}
        </p>
      )}

      {visible.length > 0 && <div className="mail-bulk-toolbar" aria-label={ru ? 'Выбор писем' : 'Message selection'}>
        <button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading} onClick={() => setSelection(selection === null ? new Set() : null)}>{selection === null ? (ru ? 'Выбрать' : 'Select') : (ru ? 'Отмена' : 'Cancel')}</button>
        {selection !== null && <>
          <span className="mail-bulk-count" role="status">{ru ? 'Выбрано: ' : 'Selected: '}{selected.length}</span>
          <button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading} onClick={() => setSelection(new Set(selected.length === visible.length ? [] : visible.map(item => item.uid)))}>{selected.length === visible.length ? (ru ? 'Снять выбор' : 'Deselect all') : (ru ? 'Выбрать все показанные' : 'Select all shown')}</button>
          <div className="mail-bulk-actions">{folder === 'inbox' && <><button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading || !selected.length} aria-label={t.markRead} title={t.markRead} onClick={() => void bulk('seen', true)}><Icon name="check" size={18} /><span>{ru ? 'Прочитано' : 'Read'}</span></button><button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading || !selected.length} aria-label={t.markUnread} title={t.markUnread} onClick={() => void bulk('seen', false)}><Icon name="mail" size={18} /><span>{ru ? 'Не прочитано' : 'Unread'}</span></button></>}
          <button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading || !selected.length} aria-label={t.starAdd} title={t.starAdd} onClick={() => void bulk('starred', true)}><Icon name="star" size={18} /><span>{ru ? 'В важные' : 'Star'}</span></button>
          <button type="button" className="chip" disabled={mutationBusy || bulkBusy || loading || !selected.length} aria-label={t.starRemove} title={t.starRemove} onClick={() => void bulk('starred', false)}><span className="mail-unstar-icon"><Icon name="star" size={18} /></span><span>{ru ? 'Из важных' : 'Unstar'}</span></button></div>
        </>}
      </div>}
      {visible.length > 0 && (
        <ul className="mail-list mailbox-polished" data-selecting={selection !== null || undefined}>
          {visible.map((item) => (
            <li key={item.uid} className="mail-item" data-selected={selection?.has(item.uid) || undefined} data-unread={!item.seen || undefined}>
              {selection !== null ? <>
                <input type="checkbox" className="mail-select-check" aria-label={displaySubject(item.subject)} checked={selection.has(item.uid)} disabled={mutationBusy || bulkBusy} onChange={() => choose(item.uid)} />
                <button type="button" className={item.seen ? 'mail-row' : 'mail-row unread'} aria-pressed={selection.has(item.uid)} disabled={mutationBusy || bulkBusy} onClick={() => choose(item.uid)}><MailPreview item={item} sent={folder === 'sent'} /></button>
              </> : <>
              <StarButton starred={item.starred === true} onClick={() => toggleStar(item)} />
              <ContextButton type="button" className={item.seen ? 'mail-row' : 'mail-row unread'} onClick={() => { if (!mutationLock.current && !bulkLock.current && !loading) setOpenUid(item.uid); }} menuTitle={displaySubject(item.subject)} swipeLeft={{label: item.starred ? t.starRemove : t.starAdd, run: () => toggleStar(item)}} swipeRight={folder === 'inbox' ? {label: item.seen ? t.markUnread : t.markRead, run: () => toggleRead(item)} : undefined} actions={[{label: openLabel, run: () => { if (!mutationLock.current && !bulkLock.current && !loading) setOpenUid(item.uid); }}, {label: ru ? 'Выбрать' : 'Select', run: () => { if (!mutationLock.current && !bulkLock.current && !loading) setSelection(new Set([item.uid])); }}, {label: item.starred ? t.starRemove : t.starAdd, run: () => toggleStar(item)}]}>
                <MailPreview item={item} sent={folder === 'sent'} />
              </ContextButton>
              </>}
            </li>
          ))}
        </ul>
      )}

      {!loading && !error && items.length > 0 && visible.length === 0 && (
        <div className="state-empty"><span className="state-empty-icon" aria-hidden="true"><Icon name={query ? 'search' : 'mail'} size={26} /></span><p>{t.noAttachmentsLoaded}</p></div>
      )}

      {!loading && !error && items.length === 0 && (
        <div className="state-empty"><span className="state-empty-icon" aria-hidden="true"><Icon name={query ? 'search' : 'mail'} size={26} /></span><p>{starredOnly ? t.starredEmpty : query || unreadOnly ? t.nothingFound : t.emptyFolder}</p></div>
      )}

      {limited && !error && (pageLimited || items.length === 0) && (
        <p className="pro-hint">
          <span className="pro-badge">{t.proBadge}</span> {t.proBrowseHint}
          {onUpgrade && (
            <button type="button" className="link-button" onClick={onUpgrade}>{t.showPlans}</button>
          )}
        </p>
      )}

      {query && loading && items.length > 0 && <p className="mail-count">{t.searching}</p>}

      {query && loading && (
        // Остановить автопродолжение поиска: ответы старых запросов игнорируются
        <button type="button" className="link-button more" onClick={() => { requestId.current++; setLoading(false); }}>
          {t.stopSearch}
        </button>
      )}

      {hasMore && !error && !(query && loading) && (
        <button
          type="button"
          className="secondary more"
          disabled={loading || mutationBusy || bulkBusy}
          onClick={() => (query && nextCursor ? load(items.length, nextCursor) : load(items.length))}
        >
          {loading ? t.loading : query ? t.searchFurther : t.showMore}
        </button>
      )}
    </div>
  );
}

interface MessageProps {
  accountId: number;
  folder: Folder;
  uid: number;
  uidValidity: number;
  request: Request;
  onBack: () => void;
  // Письмо прочитано или снова непрочитано, звездочка поставлена или снята
  onChanged: (patch: Partial<MailItem>) => void;
  // Ящик-пересылка: входа в почту нет, «прочитано» недоступно
  forward?: boolean;
}

export function MessageView({ accountId, folder, uid, uidValidity, request, onBack, onChanged, forward = false }: MessageProps) {
  const [message, setMessage] = useState<MailMessage | null>(null);
  const caution = Boolean(message?.risks?.length);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // Вид письма: с оформлением (если есть HTML) или простым текстом
  const [plain, setPlain] = useState(false);
  // Вложения со ссылками: загружаются при первом скачивании (бот достает их из почты)
  const [files, setFiles] = useState<MailFile[] | null>(null);
  const [fileBusy, setFileBusy] = useState<number | null>(null);

  const base = `/accounts/${accountId}/messages/${uid}`;
  const params = `folder=${folder}&v=${uidValidity}`;

  useEffect(() => {
    (async () => {
      try {
        const response = await request(`${base}?${params}`, 'GET', undefined, MAIL_TIMEOUT_MS);
        if (!response.ok) {
          setError(await readError(response, t.openEmailFailed));
          return;
        }
        setMessage(await response.json());
      } catch {
        setError(t.mailServerTimeout);
      }
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [uid]);

  const markRead = async (seen: boolean) => {
    setBusy(true);
    try {
      const response = await request(`${base}/${seen ? 'read' : 'unread'}?${params}`, 'POST');
      if (response.ok) {
        setMessage((current) => (current ? { ...current, seen } : current));
        onChanged({ seen });
        setStatus(seen ? t.markedRead : t.markedUnread);
      } else {
        setStatus(await readError(response, seen ? t.markReadFailed : t.markUnreadFailed));
      }
    } catch {
      setStatus(t.noServer);
    } finally {
      setBusy(false);
    }
  };

  const toggleStar = async () => {
    if (!message) return;
    const value = !message.starred;
    setBusy(true);
    const ok = await setStar(request, accountId, folder, uidValidity, uid, value);
    setBusy(false);
    if (ok) {
      setMessage((current) => (current ? { ...current, starred: value } : current));
      onChanged({ starred: value });
      setStatus(null);
    } else {
      setStatus(t.starFailed);
    }
  };

  // Ссылки на вложения: каждый раз свежие, старые живут 15 минут
  const loadFiles = async (): Promise<MailFile[] | null> => {
    try {
      const response = await request(`${base}/files?v=${uidValidity}`, 'GET', undefined, MAIL_TIMEOUT_MS);
      if (!response.ok) {
        setStatus(await readError(response, t.filesFailed));
        return null;
      }
      const result: { items: MailFile[]; skipped: string[] } = await response.json();
      setFiles(result.items);
      if (result.skipped.length > 0) setStatus(t.filesSkipped(result.skipped.join(', ')));
      return result.items;
    } catch {
      setStatus(t.mailServerTimeout);
      return null;
    }
  };

  // Номер в списке имен и номер у сервера расходятся, если бот пропустил большое вложение: ищем по имени
  const withFile = async (index: number, name: string, action: (file: MailFile) => Promise<void>) => {
    setFileBusy(index);
    setStatus(null);
    try {
      const list = await loadFiles();
      const file = list?.find((item) => item.name === name) ?? list?.find((item) => item.index === index);
      if (file) await action(file);
      else if (list) setStatus(t.filesFailed);
    } finally {
      setFileBusy(null);
    }
  };

  const download = (index: number, name: string) => withFile(index, name, async (file) => {
    // Штатное окно сохранения Telegram; клиент без него получает файл в чат с ботом
    if (downloadFile(absoluteServerUrl(file.url), file.name)) return;
    await toChatOnce(t.downloadFallback);
  });

  // Запасной путь - файлы в чат с ботом, но один раз: повторные нажатия не дублируют их
  const sentToChat = useRef(false);
  const toChatOnce = async (text: string) => {
    if (message?.hideChatActions) {
      setStatus(ru ? 'Этот клиент не поддерживает действие. Отправка в чат отключена в настройках уведомлений.' : 'Unsupported here. Sending files to chat is disabled in notification settings.');
      return;
    }
    if (!sentToChat.current) {
      await sendAttachments();
      sentToChat.current = true;
    }
    setStatus(text);
  };

  // Сначала выбор чата Telegram; старый клиент - системное «Поделиться», затем чат с ботом
  const share = (index: number, name: string) => withFile(index, name, async (file) => {
    if (!message?.hideChatActions) try {
      const response = await request(`${base}/files/${file.index}/share?v=${uidValidity}`, 'POST', undefined, MAIL_TIMEOUT_MS);
      if (response.ok) {
        const { id } = await response.json() as { id: string };
        const result = await shareMessage(id);
        if (result !== 'unsupported') return;
      }
    } catch {
      // ниже запасные пути
    }
    const navigatorShare = navigator as Navigator & { canShare?: (data: ShareData) => boolean };
    try {
      const response = await fetch(absoluteServerUrl(file.url));
      if (!response.ok) throw new Error(String(response.status));
      const blob = await response.blob();
      const shared = new File([blob], file.name, { type: file.type || blob.type });
      if (typeof navigator.share === 'function' && navigatorShare.canShare?.({ files: [shared] })) {
        await navigator.share({ files: [shared], title: file.name });
        return;
      }
    } catch (failure) {
      // Пользователь закрыл окно «Поделиться» - это не ошибка
      if (failure instanceof DOMException && failure.name === 'AbortError') return;
    }
    // Нет системного «Поделиться»: файл придет в чат, оттуда его можно переслать
    await toChatOnce(t.shareFallback);
  });

  // Картинки и PDF смотрим прямо в приложении, остальное скачиваем
  const [viewer, setViewer] = useState<{ file: MailFile; kind: 'image' | 'pdf' } | null>(null);
  const preview = (index: number, name: string) => withFile(index, name, async (file) => {
    const kind = previewKind(file);
    if (kind) setViewer({ file, kind });
    else if (!downloadFile(absoluteServerUrl(file.url), file.name)) {
      await toChatOnce(t.downloadFallback);
    }
  });

  const sendAttachments = async () => {
    setBusy(true);
    sentToChat.current = true;
    try {
      const response = await request(`${base}/attachments?${params}`, 'POST');
      setStatus(response.ok
        ? t.sendingToChat
        : await readError(response, t.sendAttachmentsFailed));
    } catch {
      setStatus(t.noServer);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="mail-view">
      <div className="mail-head">
        <button type="button" className="link-button back" onClick={onBack}>{t.backToList}</button>
      </div>

      {error && <div className="notice notice-error">{error}</div>}
      {!error && !message && <MailLoading label={t.openingEmail} letter />}

      {message && (
        <article className="message">
          <div className="message-subject-row">
            <h2 className="message-subject">{displaySubject(message.subject)}</h2>
            <StarButton starred={message.starred === true} disabled={busy} onClick={toggleStar} />
          </div>
          <LetterHeader key={message.uid} message={message} />
          <MailWarning risks={message.risks} />

          {message.attachments.length > 0 && folder === 'inbox' && (
            <ul className="message-files">
              {message.attachments.map((name, index) => (
                <li key={`${index}-${name}`} className="message-file">
                  <ContextButton
                    menuTitle={name} actions={[{label: openLabel, run: () => preview(index, name)}, {label: t.download, run: () => download(index, name)}, {label: t.share, run: () => share(index, name)}]}
                    type="button"
                    className="message-file-name"
                    disabled={fileBusy !== null}
                    onClick={() => preview(index, name)}
                  >
                    {fileIcon(name)} {name}
                    {files?.find((file) => file.name === name) && (
                      <span className="message-file-size">{formatSize(files.find((file) => file.name === name)?.size ?? 0)}</span>
                    )}
                  </ContextButton>
                  <button
                    type="button"
                    className="icon-button"
                    disabled={fileBusy !== null}
                    aria-label={t.download}
                    title={t.download}
                    onClick={() => download(index, name)}
                  >
                    {fileBusy === index ? '…' : <Icon name="download" size={20} />}
                  </button>
                  <button
                    type="button"
                    className="icon-button"
                    disabled={fileBusy !== null}
                    aria-label={t.share}
                    title={t.share}
                    onClick={() => share(index, name)}
                  >
                    <Icon name="share" size={20} />
                  </button>
                </li>
              ))}
            </ul>
          )}
          {message.attachments.length > 0 && folder !== 'inbox' && (
            <ul className="message-attachments">
              {message.attachments.map((name, index) => (
                <li key={`${index}-${name}`}>📎 {name}</li>
              ))}
            </ul>
          )}

          <div className="message-actions">
            {folder === 'inbox' && !forward && (
              <button type="button" className="secondary" disabled={busy} onClick={() => markRead(!message.seen)}>
                <Icon name={message.seen ? 'mail' : 'check'} size={17} />
                {message.seen ? t.markUnread : t.markRead}
              </button>
            )}
            {folder === 'inbox' && !message.hideChatActions && message.attachments.length > 0 && (
              <button type="button" className="secondary" disabled={busy} onClick={sendAttachments}>
                {t.attachmentsToChat}
              </button>
            )}
          </div>
          {status && <p className="field-hint">{status}</p>}

          {viewer && (
            <FileViewer
              file={viewer.file}
              kind={viewer.kind}
              onClose={() => setViewer(null)}
              onDownload={() => download(viewer.file.index, viewer.file.name)}
              onShare={() => share(viewer.file.index, viewer.file.name)}
            />
          )}

          {message.html && (
            <div className="segmented message-view-mode" role="tablist">
              <button type="button" role="tab" aria-selected={!plain} onClick={() => setPlain(false)}>{t.viewDesigned}</button>
              <button type="button" role="tab" aria-selected={plain} onClick={() => setPlain(true)}>{t.viewPlain}</button>
            </div>
          )}
          {message.html && !plain
            ? <MailHtml html={message.html} caution={caution} />
            : <MailText text={message.body ?? t.noText} caution={caution} />}
        </article>
      )}
    </div>
  );
}
