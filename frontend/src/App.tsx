import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import './App.css'
import './ui-polish.css'
import './interface-states.css'
import './final-polish.css'
import { useTabSlide } from './useTabSlide'
import { pulse } from './feedback'
import { initData, launchParam, showBackButton } from './telegram'
import { lang, rememberLang, t, type Lang } from './i18n'
import { LOGIN_TIMEOUT_MS, describeError, errorText, request, sleep } from './api'
import { withDefaults, type MailFilters } from './mailFilters'
import type { NotificationSettings } from './NotificationsSection'

import { hasPro, type PlanInfo, type PlanId } from './plan'
import { eligibleOffer, PROMOTION_TARGET, type Promotion } from './promotion'
import type { ReferralInfo } from './ReferralSection'
import { Sky } from './Sky'
import { loadSkyEnabled, saveSkyEnabled } from './skySettings'
import type { Account, Forwarding, NoticeKind } from './types'
import { Icon, Notice } from './ui'
import { Home, Onboarding } from './screens/Home'
import type { HomeSection } from './screens/MailDashboard'
import type { AddMode } from './screens/Add'
import type { PasswordForm } from './screens/AddPassword'






import type { AdminSection, UserFilter } from './screens/Admin'




const MailboxView = lazy(() => import('./MailboxView').then(module => ({ default: module.MailboxView })));
const MessageView = lazy(() => import('./MailboxView').then(module => ({ default: module.MessageView })));
const AddScreen = lazy(() => import('./screens/Add').then(module => ({ default: module.AddScreen })));
const AddPassword = lazy(() => import('./screens/AddPassword').then(module => ({ default: module.AddPassword })));
const ForwardSetup = lazy(() => import('./screens/ForwardSetup').then(module => ({ default: module.ForwardSetup })));
const MailboxScreen = lazy(() => import('./screens/Mailbox').then(module => ({ default: module.MailboxScreen })));
const FiltersScreen = lazy(() => import('./screens/Filters').then(module => ({ default: module.FiltersScreen })));
const GroupScreen = lazy(() => import('./screens/SubScreens').then(module => ({ default: module.GroupScreen })));
const PasswordScreen = lazy(() => import('./screens/SubScreens').then(module => ({ default: module.PasswordScreen })));
const PlanScreen = lazy(() => import('./screens/Plan').then(module => ({ default: module.PlanScreen })));
const SearchScreen = lazy(() => import('./screens/Search').then(module => ({ default: module.SearchScreen })));
const AdminBroadcastScreen = lazy(() => import('./screens/Admin').then(module => ({ default: module.AdminBroadcastScreen })));
const AdminTab = lazy(() => import('./screens/Admin').then(module => ({ default: module.AdminTab })));
const AdminUserScreen = lazy(() => import('./screens/Admin').then(module => ({ default: module.AdminUserScreen })));
const SupportScreen = lazy(() => import('./screens/Support').then(module => ({ default: module.SupportScreen })));
const NotificationHistoryScreen = lazy(() => import('./screens/NotificationHistory').then(module => ({ default: module.NotificationHistoryScreen })));
const SettingsScreen = lazy(() => import('./screens/Settings').then(module => ({ default: module.SettingsScreen })));

type Tab = 'home' | 'plan' | 'settings' | 'admin';

// Экраны поверх вкладок: открываются по нажатию, «Назад» возвращает к предыдущему
type Route =
  | { name: 'add'; draft?: { email: string; providerId: string; mode: AddMode } }
  | { name: 'addPassword'; email: string; providerId: string }
  | { name: 'forward'; id: number }
  | { name: 'mailbox'; id: number }
  | { name: 'filters'; id: number }
  | { name: 'group'; id: number }
  | { name: 'password'; id: number }
  | { name: 'mail'; id: number; q?: string }
  | { name: 'search' }
  | { name: 'adminUser'; id: number }
  | { name: 'adminBroadcast' }
  | { name: 'support' }
  | { name: 'notificationHistory' }
  | { name: 'message'; accountId: number; v: number; uid: number };

// Пока приложение открыто, статусы ящиков обновляются сами
const REFRESH_INTERVAL_MS = 15000;
// После оплаты сервер узнает о ней из сообщения Telegram: проверяем тариф несколько раз
const PLAN_POLL_ATTEMPTS = 6;
const PLAN_POLL_DELAY_MS = 1500;
// Сообщения об успехе исчезают сами, об ошибке - висят, пока их не закроют
const NOTICE_HIDE_MS = 4500;

function App() {
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [loading, setLoading] = useState(true);
  // Список ящиков хоть раз загрузился: без этого при ошибке связи показали бы экран первого запуска
  const [loaded, setLoaded] = useState(false);
  const [plan, setPlan] = useState<PlanInfo | null>(null);
  const [preferredPlan, setPreferredPlan] = useState<PlanId | undefined>();
  const [referral, setReferral] = useState<ReferralInfo | null>(null);
  const [forwarding, setForwarding] = useState<Forwarding | null>(null);
  const [notice, setNotice] = useState<{ kind: NoticeKind; text: string } | null>(
    initData ? null : { kind: 'error', text: t.openFromTelegram },
  );
  // Открыли из сводки пробного периода (?open=plan) - сразу экран тарифа
  const [tab, setTab] = useState<Tab>(() => (launchParam() === 'plan' ? 'plan' : 'home'));
  // Открыли из кнопки «Открыть» под письмом: сразу показываем это письмо
  const [stack, setStack] = useState<Route[]>(() => {
    const match = /^m(\d+)_(\d+)_(\d+)$/.exec(launchParam() ?? '');
    return match ? [{ name: 'message', accountId: Number(match[1]), v: Number(match[2]), uid: Number(match[3]) }] : [];
  });
  const [busy, setBusy] = useState(false);
  const connecting = useRef(false);
  const accountRequest = useRef(0);
  const accountRequestsInFlight = useRef(0);
  const [sky, setSky] = useState(loadSkyEnabled);
  // Админ-панель: раздел и фильтр людей сохраняются при переходах
  const [homeSection, setHomeSection] = useState<HomeSection>('overview');
  const [adminSection, setAdminSection] = useState<AdminSection>('overview');
  const [adminFilter, setAdminFilter] = useState<UserFilter>('all');
  const mainRef = useRef<HTMLElement>(null);

  const notify = useCallback((kind: NoticeKind, text: string) => setNotice(text ? { kind, text } : null), []);

  useEffect(() => {
    if (!notice || notice.kind === 'error') return;
    const timer = setTimeout(() => setNotice(null), NOTICE_HIDE_MS);
    return () => clearTimeout(timer);
  }, [notice]);

  const push = (route: Route) => setStack((current) => [...current, route]);
  const pop = useCallback(() => {
    if (!connecting.current) setStack((current) => current.slice(0, -1));
  }, []);
  const reset = (routes: Route[] = []) => setStack(routes);
  const top = stack[stack.length - 1];

  const scrollPositions = useRef(new Map<string, { page: number; main: number }>());
  const screenKey = top ? JSON.stringify([tab, stack.length, top.name, 'id' in top ? top.id : 'accountId' in top ? top.accountId : null, 'uid' in top ? top.uid : null]) : tab;
  useLayoutEffect(() => {
    const main = mainRef.current;
    if (!main) return;
    const saved = scrollPositions.current.get(screenKey);
    window.scrollTo(0, saved?.page ?? 0);
    main.scrollTo(0, saved?.main ?? 0);
    const positions = scrollPositions.current;
    const record = () => {
      positions.set(screenKey, { page: window.scrollY, main: main.scrollTop });
      if (positions.size > 64) positions.delete(positions.keys().next().value!);
    };
    window.addEventListener('scroll', record, { passive: true });
    main.addEventListener('scroll', record, { passive: true });
    return () => {
      window.removeEventListener('scroll', record);
      main.removeEventListener('scroll', record);
    };
  }, [screenKey]);

  // Системная кнопка «Назад» Telegram; письма управляют ею сами
  useEffect(() => {
    // Просмотр писем и поиск сами ведут кнопку «Назад»: из письма - к списку
    if (!top || top.name === 'mail' || top.name === 'search') return;
    return showBackButton(pop);
  }, [top, pop]);

  const fetchAccounts = (silent = false, periodic = false): Promise<void> => {
    if (periodic && accountRequestsInFlight.current > 0) return Promise.resolve();
    const generation = ++accountRequest.current;
    accountRequestsInFlight.current++;
    return request('/accounts')
    .then(async (response) => {
      if (response.ok) {
        const result: Account[] = await response.json();
        if (generation === accountRequest.current) {
          setAccounts(previous => JSON.stringify(previous) === JSON.stringify(result) ? previous : result);
          setLoaded(true);
        }
      } else if (!silent) {
        notify('error', await errorText(response, t.loadMailboxesFailed));
      }
    })
    .catch((error: unknown) => {
      if (!silent) notify('error', describeError(error));
    })
    .finally(() => {
      accountRequestsInFlight.current--;
      if (generation === accountRequest.current) setLoading(false);
    });
  };

  const fetchPlan = (): Promise<PlanInfo | null> => request('/plan')
    .then(async (response) => {
      if (!response.ok) return null;
      const info: PlanInfo = await response.json();
      setPlan(info);
      return info;
    })
    .catch(() => null);

  const fetchJson = <T,>(url: string, set: (value: T) => void): Promise<void> => request(url)
    .then(async (response) => {
      if (response.ok) set(await response.json());
    })
    .catch(() => { /* без связи раздел просто не показываем */ });

  useEffect(() => {
    fetchAccounts();
    fetchPlan();
    fetchJson<ReferralInfo>('/referral', setReferral);
    fetchJson<Forwarding>('/forwarding', setForwarding);
    const refreshVisible = () => {
      if (document.visibilityState === 'visible') void fetchAccounts(true, true);
    };
    const timer = setInterval(refreshVisible, REFRESH_INTERVAL_MS);
    document.addEventListener('visibilitychange', refreshVisible);
    return () => {
      clearInterval(timer);
      document.removeEventListener('visibilitychange', refreshVisible);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Язык мог быть выбран в боте (/language) или на другом устройстве: сверяемся с сервером один раз
  useEffect(() => {
    if (!initData) return;
    (async () => {
      try {
        const response = await request('/language');
        if (!response.ok) return;
        const { language } = await response.json();
        // Перезагружаемся, только если язык удалось запомнить: иначе была бы бесконечная перезагрузка
        if ((language === 'ru' || language === 'en') && language !== lang && rememberLang(language)) {
          window.location.reload();
        }
      } catch {
        // без связи остаемся на текущем языке
      }
    })();
  }, []);

  const withNotice = async (action: () => Promise<Response>, failPrefix: string, onOk: (response: Response) => Promise<void> | void): Promise<boolean> => {
    try {
      const response = await action();
      if (response.ok) {
        await onOk(response);
        return true;
      }
      notify('error', await errorText(response, failPrefix));
    } catch (error) {
      notify('error', describeError(error));
    }
    return false;
  };

  const showPlans = (preferred?: PlanId) => {
    setPreferredPlan(preferred);
    reset();
    setTab('plan');
  };

  const openPromotion = (placement: Promotion) => {
    const target = PROMOTION_TARGET[placement];
    if (eligibleOffer(plan, target)) {
      void request('/plan/promotion', 'POST', { placement, action: 'click' }).catch(() => undefined);
    }
    showPlans(target);
  };

  // Подключение

  const continueAdd = async (mode: AddMode, email: string, providerId: string) => {
    if (connecting.current) return;
    if (mode === 'password') {
      setStack(current => current[current.length - 1]?.name === 'add'
        ? [...current.slice(0, -1), { name: 'add', draft: { email, providerId, mode } }, { name: 'addPassword', email, providerId }]
        : current);
      return;
    }
    connecting.current = true;
    setBusy(true);
    await withNotice(() => request('/accounts/forward', 'POST', { name: '', email }), t.addFailed, async (response) => {
      const added: Account = await response.json();
      await fetchAccounts(true);
      setAccounts(current => current.some(a => a.id === added.id) ? current : [...current, added]);
      reset([{ name: 'forward', id: added.id }]);
    });
    connecting.current = false;
    setBusy(false);
  };

  const addWithPassword = async (form: PasswordForm) => {
    if (connecting.current) return;
    connecting.current = true;
    setBusy(true);
    notify('info', t.checkingLogin);
    await withNotice(
      () => request('/accounts', 'POST', { name: form.name, host: form.host, port: 993, username: form.email, appPassword: form.password }, LOGIN_TIMEOUT_MS),
      t.addFailed,
      async () => {
        notify('ok', t.mailboxAdded);
        await fetchAccounts(true);
        reset();
      },
    );
    connecting.current = false;
    setBusy(false);
  };

  // Ящик

  const saveFilters = (account: Account, filters: MailFilters) =>
    withNotice(() => request(`/accounts/${account.id}/filters`, 'PUT', filters), t.filtersFailed, async (response) => {
      const saved = withDefaults(await response.json());
      setAccounts((current) => current.map((item) => (item.id === account.id ? { ...item, filters: saved } : item)));
    });

  const testDelivery = (account: Account) =>
    withNotice(() => request(`/accounts/${account.id}/test`, 'POST'), t.deliveryTestFailed, () => {
      notify('ok', t.deliveryTestSent);
    });

  const updatePassword = (account: Account, password: string) => {
    notify('info', t.checkingPassword(account.email));
    return withNotice(
      () => request(`/accounts/${account.id}/password`, 'PUT', { appPassword: password }, LOGIN_TIMEOUT_MS),
      t.passwordFailed,
      async () => {
        notify('ok', t.passwordUpdated(account.email));
        await fetchAccounts(true);
        pop();
      },
    );
  };

  const deleteAccount = (account: Account) =>
    withNotice(() => request(`/accounts/${account.id}`, 'DELETE'), t.removeFailed, async () => {
      notify('ok', t.mailboxRemoved(account.email));
      reset();
      await fetchAccounts(true);
    });

  const createGroupLink = async (account: Account): Promise<string | null> => {
    let link: string | null = null;
    await withNotice(() => request(`/accounts/${account.id}/group`, 'POST'), t.groupLinkFailed, async (response) => {
      link = (await response.json()).link;
    });
    return link;
  };

  const unlinkGroup = (account: Account) =>
    withNotice(() => request(`/accounts/${account.id}/group`, 'DELETE'), t.groupUnlinkFailed, async () => {
      notify('ok', t.groupUnlinked);
      await fetchAccounts(true);
    });

  // Тариф

  const refreshAfterPayment = async () => {
    const before = plan;
    for (let attempt = 0; attempt < PLAN_POLL_ATTEMPTS; attempt++) {
      const info = await fetchPlan();
      if (info && (info.plan !== before?.plan || info.expiresAt !== before?.expiresAt)) break;
      await sleep(PLAN_POLL_DELAY_MS);
    }
    await fetchAccounts(true);
  };

  const createInvoice = async (offerId: string): Promise<string | null> => {
    let link: string | null = null;
    await withNotice(() => request('/plan/invoice', 'POST', { offer: offerId }), t.paymentFailed, async (response) => {
      link = (await response.json()).link;
    });
    return link;
  };

  const startTrial = async () => {
    notify('info', t.trialStarting);
    return withNotice(() => request('/plan/trial', 'POST'), t.trialFailed, async (response) => {
      setPlan(await response.json());
      notify('ok', t.trialStarted);
      await fetchAccounts(true);
    });
  };

  const setAutoRenew = (enabled: boolean) =>
    withNotice(() => request('/plan/autorenew', 'PUT', { enabled }), t.autoRenewFailed, async (response) => {
      setPlan(await response.json());
      notify('ok', enabled ? t.autoRenewOn : t.autoRenewOff);
    });

  // Настройки

  const loadSettings = async (): Promise<NotificationSettings | null> => {
    try {
      const response = await request('/settings');
      return response.ok ? await response.json() : null;
    } catch {
      return null;
    }
  };

  const saveSettings = async (settings: NotificationSettings): Promise<NotificationSettings | null> => {
    let saved: NotificationSettings | null = null;
    await withNotice(() => request('/settings', 'PUT', settings), t.notifyFailed, async (response) => {
      notify('ok', t.notifySaved);
      saved = await response.json();
    });
    return saved;
  };

  const saveLanguage = (value: Lang) => withNotice(() => request('/language', 'PUT', { language: value }), t.noServer, () => undefined);

  const deleteAll = () =>
    withNotice(() => request('/me', 'DELETE'), t.dataDeleteFailed, () => {
      setAccounts([]);
      notify('ok', t.dataDeleted);
    });

  const toggleSky = (enabled: boolean) => {
    setSky(enabled);
    saveSkyEnabled(enabled);
  };

  // Отрисовка

  const accountOf = (id: number) => accounts.find((account) => account.id === id);
  const pro = hasPro(plan);
  const business = plan === null || plan.plan === 'BUSINESS';
  const upgrade = (placement: Promotion) => plan?.billingEnabled ? () => openPromotion(placement) : undefined;
  const forwardingEnabled = forwarding?.enabled === true;

  const renderRoute = (route: Route) => {
    switch (route.name) {
      case 'adminUser':
        return <AdminUserScreen key={route.id} userId={route.id} notify={notify} onBack={pop} />;
      case 'notificationHistory':
        return <NotificationHistoryScreen accounts={accounts} onBack={pop} />;
      case 'support':
        return <SupportScreen notify={notify} onBack={pop} />;
      case 'adminBroadcast':
        return <AdminBroadcastScreen notify={notify} onBack={pop} />;
      case 'message':
        return (
          <div className="screen">
            <MessageView
              accountId={route.accountId}
              folder="inbox"
              uid={route.uid}
              uidValidity={route.v}
              request={request}
              forward={accounts.some((account) => account.id === route.accountId && Boolean(account.forwardAddress))}
              onBack={pop}
              onChanged={() => undefined}
            />
          </div>
        );
      case 'search':
        return (
          <SearchScreen
            request={request}
            pro={pro}
            mailboxes={accounts.filter((account) => !account.forwardAddress)}
            hasForwardMailboxes={accounts.some((account) => Boolean(account.forwardAddress))}
            onUpgrade={upgrade('search')}
            onOpenMailbox={(id, q) => push({ name: 'mail', id, q })}
            onBack={pop}
          />
        );
      case 'add':
        return (
          <AddScreen
            draft={route.draft}
            forwardingEnabled={forwardingEnabled}
            busy={busy}
            onBack={pop}
            onProvider={(detail) => request('/funnel', 'POST', { step: 'provider', detail }).catch(() => undefined)}
            onContinue={continueAdd}
          />
        );
      case 'addPassword':
        return (
          <AddPassword
            email={route.email}
            initialProviderId={route.providerId}
            forwardingEnabled={forwardingEnabled}
            busy={busy}
            onBack={pop}
            onSubmit={addWithPassword}
            onSwitchToForward={() => continueAdd('forward', route.email, route.providerId)}
          />
        );
    }

    const account = accountOf(route.id);
    if (!account) return <p className="empty">{loading ? t.loadingMailboxes : t.loadMailboxesFailed}</p>;

    switch (route.name) {
      case 'forward':
        return <ForwardSetup key={account.id} account={account} onBack={pop} onDone={() => reset()} onRefresh={() => fetchAccounts()} />;
      case 'mailbox':
        return (
          <MailboxScreen
            account={account}
            onBack={pop}
            onOpenMails={() => push({ name: 'mail', id: account.id })}
            onFilters={() => push({ name: 'filters', id: account.id })}
            onGroup={() => push({ name: 'group', id: account.id })}
            onPassword={() => push({ name: 'password', id: account.id })}
            onForward={() => push({ name: 'forward', id: account.id })}
            onSaveFilters={(filters) => saveFilters(account, filters)}
            onTest={() => testDelivery(account)}
            onDelete={() => deleteAccount(account)}
          />
        );
      case 'filters':
        return (
          <FiltersScreen
            account={account}
            pro={pro}
            onUpgrade={upgrade('filters')}
            onBack={pop}
            onSave={async (filters) => {
              const ok = await saveFilters(account, filters);
              if (ok) notify('ok', t.filtersSaved(account.email));
              return ok;
            }}
          />
        );
      case 'group':
        return (
          <GroupScreen
            account={account}
            business={business}
            createLink={() => createGroupLink(account)}
            unlink={() => unlinkGroup(account)}
            onUpgrade={upgrade('group')}
            onBack={pop}
          />
        );
      case 'password':
        return <PasswordScreen account={account} onSave={(password) => updatePassword(account, password)} onBack={pop} />;
      case 'mail':
        return (
          <MailboxView
            account={account}
            request={request}
            limited={!pro}
            onUpgrade={upgrade('mail')}
            onClose={pop}
            initialQuery={route.q}
          />
        );
    }
  };

  const onboarding = tab === 'home' && !top && loaded && accounts.length === 0 && Boolean(initData);

  const renderTab = () => {
    switch (tab) {
      case 'home':
        return onboarding
          ? <Onboarding onStart={() => push({ name: 'add' })} />
          : (
            <Home
              section={homeSection}
              onSection={setHomeSection}
              onHistory={() => push({ name: 'notificationHistory' })}
              accounts={accounts}
              loading={loading}
              plan={plan}
              onOpen={(account) => push({ name: 'mailbox', id: account.id })}
              onAdd={() => push({ name: 'add' })}
              onPlan={() => showPlans()}
              onPromotion={openPromotion}
              onSearch={() => push({ name: 'search' })}
            />
          );
      case 'plan':
        return (
          <PlanScreen
            info={plan}
            preferredPlan={preferredPlan}
            referral={referral}
            createInvoice={createInvoice}
            onPaid={refreshAfterPayment}
            startTrial={startTrial}
            setAutoRenew={setAutoRenew}
            notify={notify}
          />
        );
      case 'admin':
        return (
          <AdminTab
            section={adminSection}
            onSection={setAdminSection}
            filter={adminFilter}
            onFilter={setAdminFilter}
            onOpenUser={(id) => push({ name: 'adminUser', id })}
            onBroadcast={() => push({ name: 'adminBroadcast' })}
            notify={notify}
          />
        );
      case 'settings':
        return (
          <SettingsScreen
            load={loadSettings}
            save={saveSettings}
            saveLanguage={saveLanguage}
            sky={sky}
            onSky={toggleSky}
            onDeleteAll={deleteAll}
            onSupport={() => push({ name: 'support' })}
            onNotificationHistory={() => push({ name: 'notificationHistory' })}
          />
        );
    }
  };

  const tabs: { id: Tab; icon: 'mail' | 'star' | 'settings' | 'shield'; label: string }[] = [
    { id: 'home', icon: 'mail', label: t.tabMailboxes },
    { id: 'plan', icon: 'star', label: t.tabPlan },
    { id: 'settings', icon: 'settings', label: t.tabSettings },
    // Только админам из .env (сервер проверяет каждый запрос)
    ...(plan?.admin ? [{ id: 'admin' as const, icon: 'shield' as const, label: 'Админ' }] : []),
  ];
  const showTabs = !top && !onboarding;
  const selectedTab = tabs.findIndex(item => item.id === tab);
  const selectTab = (next: Tab) => {
    if (next === tab) return;
    pulse('change');
    if (next === 'plan') setPreferredPlan(undefined);
    setTab(next);
  };
  const tabSlide = useTabSlide(showTabs ? tabs.length : 0, selectedTab, index => selectTab(tabs[index].id));

  return (
    <div className={showTabs ? 'tab-layout' : undefined}>
      {sky && <Sky />}
      <main ref={mainRef} className={showTabs ? 'app with-tabs' : 'app'}>
        <Suspense fallback={<p className="empty" role="status">{lang === 'ru' ? 'Загрузка…' : 'Loading…'}</p>}>
          {top ? <div key={screenKey} className="screen-enter">{renderRoute(top)}</div> : <div key={tab} className="screen-fade">{renderTab()}</div>}
        </Suspense>
      </main>

      {notice && <Notice kind={notice.kind} text={notice.text} onClose={() => setNotice(null)} />}

      {showTabs && (
        <nav className="tabbar" aria-label={t.tabMailboxes} {...tabSlide}>
          {selectedTab >= 0 && (
            <span className="tab-track" aria-hidden="true">
              <span className="tab-highlight" style={{
                width: `${100 / tabs.length}%`,
                transform: `translateX(var(--tab-preview, ${100 * selectedTab}%))`,
              }} />
            </span>
          )}
          {tabs.map((item) => (
            <button
              key={item.id}
              type="button"
              className="tab"
              aria-current={tab === item.id ? 'page' : undefined}
              onClick={() => selectTab(item.id)}
            >
              <Icon name={item.icon} size={24} />
              {item.label}
            </button>
          ))}
        </nav>
      )}
    </div>
  );
}

export default App
