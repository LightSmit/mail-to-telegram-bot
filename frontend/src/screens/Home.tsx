import '../subscription-redesign.css'
import { useEffect, useRef, useState } from 'react'
import '../promotion.css'
import '../home-mailboxes.css'
import { lang, t } from '../i18n'
import { MailDashboard, MailHomeTabs, type HomeSection } from './MailDashboard'
import { request } from '../api'
import { homePromotion, limitPromotion, showUsage, type Promotion } from '../promotion'
import { MailLoading } from '../MailLoading'
import type { PlanInfo } from '../plan'
import { displayName, statusLabel, statusTone, type Account } from '../types'
import { Avatar, Group, Icon, ScreenHeader, StatusLine } from '../ui'

// Первый запуск: ни одного ящика - рассказываем, что умеет бот, и ведем к подключению
export function Onboarding({ onStart }: { onStart: () => void }) {
  const features = [
    { icon: 'lock' as const, tone: 'green', title: t.onbF1Title, text: t.onbF1Text },
    { icon: 'filter' as const, tone: 'blue', title: t.onbF2Title, text: t.onbF2Text },
    { icon: 'key' as const, tone: 'violet', title: t.onbF3Title, text: t.onbF3Text },
  ];
  return (
    <div className="screen onboarding subscription-onboarding">
      <div className="onb-hero subscription-onb-hero" aria-hidden="true">
        <svg width="200" height="140" viewBox="0 0 200 140" fill="none">
          <rect x="8" y="30" width="96" height="70" rx="12" className="onb-envelope" />
          <path d="M14 38l42 32 42-32" className="onb-envelope-flap" />
          <path d="M112 66h22" className="onb-dash" />
          <circle cx="160" cy="66" r="34" className="onb-plane-bg" />
          <path d="M144 66l30-13-6 29-9-8-6 7v-9l13-12" className="onb-plane" />
        </svg>
      </div>
      <div className="onb-text">
        <h1 className="screen-title large">{t.onbTitle}</h1>
        <p className="onb-lede">{t.onbLede}</p>
      </div>
      <ul className="onb-features">
        {features.map((feature) => (
          <li key={feature.title}>
            <span className={`onb-icon tone-bg-${feature.tone}`}><Icon name={feature.icon} size={20} /></span>
            <span className="onb-feature-text">
              <span className="onb-feature-title">{feature.title}</span>
              <span className="onb-feature-hint">{feature.text}</span>
            </span>
          </li>
        ))}
      </ul>
      <div className="bottom-actions">
        <button type="button" className="primary big" onClick={onStart}>{t.onbCta}</button>
        <p className="bottom-note">{t.onbNote}</p>
      </div>
    </div>
  );
}

interface HomeProps {
  section: HomeSection;
  onSection: (section: HomeSection) => void;
  onHistory: () => void;
  accounts: Account[];
  loading: boolean;
  plan: PlanInfo | null;
  onOpen: (account: Account) => void;
  onAdd: () => void;
  onPlan: () => void;
  onSearch: () => void;
  onPromotion: (placement: Promotion) => void;
}

function HomeOffer({ placement, plan, onPromotion }: { placement: Promotion; plan: PlanInfo; onPromotion: (placement: Promotion) => void }) {
  const key = 'mailbot.promo.hidden.' + placement;
  const [hidden, setHidden] = useState(() => {
    try { return sessionStorage.getItem(key) === '1'; } catch { return false; }
  });
  const element = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (hidden || !element.current || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(entries => {
      if (document.visibilityState === 'visible' && entries.some(entry => entry.isIntersecting && entry.intersectionRatio >= 0.5)) {
        void request('/plan/promotion', 'POST', { placement, action: 'view' }).catch(() => undefined);
        observer.disconnect();
      }
    }, { threshold: 0.5 });
    observer.observe(element.current);
    return () => observer.disconnect();
  }, [placement, hidden]);
  if (hidden) return null;
  const trial = placement === 'home_trial';
  const business = placement === 'home_business';
  return (
    <div ref={element} className="promo-card">
      <button className="promo-close" type="button" aria-label={t.promoDismiss} onClick={() => {
        setHidden(true);
        try { sessionStorage.setItem(key, '1'); } catch { /* storage unavailable */ }
      }}><Icon name="close" size={18} /></button>
      <span className="promo-title">{trial ? t.trialTitle(plan.trialDays ?? 0) : business ? t.promoBusinessTitle : t.promoProTitle}</span>
      <p className="promo-copy">{trial ? t.trialText : business ? t.promoBusinessText : t.promoProText}</p>
      <button className="tinted big" type="button" onClick={() => onPromotion(placement)}>{trial ? t.promoTrialDetails : t.promoCompare}</button>
    </div>
  );
}

export function Home({ accounts, loading, plan, onOpen, onAdd, onPlan, onSearch, onPromotion, section, onSection, onHistory }: HomeProps) {
  // Поиск по всем ящикам имеет смысл, когда есть хотя бы один ящик с входом в почту
  const searchable = accounts.some((account) => !account.forwardAddress);
  const limit = plan?.maxMailboxes;
  const usage = !loading && showUsage(plan, accounts.length);
  const limitOffer = !loading ? limitPromotion(plan, accounts.length) : null;
  const offer = !loading ? homePromotion(plan, accounts.length) : null;
  return (
    <div className="screen home-screen">
      <ScreenHeader
        large
        title={accounts.length > 0 ? (lang === 'ru' ? 'Моя почта' : 'My mail') : t.tabMailboxes}
        subtitle={section === 'mailboxes' || accounts.length === 0 ? t.homeLede : undefined}
        right={plan && plan.billingEnabled && (
          <button type="button" className={`plan-pill plan-pill-${plan.plan.toLowerCase()}`} onClick={onPlan}>
            {t.planName(plan.plan)}
          </button>
        )}
      />

      {accounts.length > 0 && <MailHomeTabs section={section} onChange={onSection} />}

      {!loading && searchable && (
        <button type="button" className="search-field search-bar" onClick={onSearch}>
          <Icon name="search" size={18} />
          <span className="search-bar-text">{t.searchAll}</span>
          {plan && plan.billingEnabled && plan.plan === 'FREE' && <span className="pro-badge">{t.proBadge}</span>}
        </button>
      )}

      {!loading && accounts.length > 0 && section !== 'mailboxes' ? (
        <MailDashboard section={section} accounts={accounts} onOpen={onOpen} onHistory={onHistory} onMailboxes={() => onSection('mailboxes')} onAnalytics={() => onSection('analytics')} />
      ) : loading ? (
        <MailLoading label={t.loadingMailboxes} />
      ) : (
        <Group
          className="mailbox-stack home-mailboxes"
          title={t.connectedTitle}
          footer={limit ? t.mailboxesFooter(limit) : undefined}
        >
          {accounts.map((account) => {
            const tone = statusTone(account);
            return (
              <button key={account.id} type="button" className={`row mailbox-row home-mailbox-card home-mailbox-${tone}`} onClick={() => onOpen(account)}>
                <span className="home-mailbox-heading">
                  <Avatar text={displayName(account)} />
                  <span className="row-text">
                    <span className="row-title">{displayName(account)}</span>
                    {displayName(account) !== account.email && <span className="row-subtitle">{account.email}</span>}
                  </span>
                  <Icon name="chevron-right" size={16} className="row-chevron" />
                </span>
                <span className="home-mailbox-meta">
                  <StatusLine tone={tone}>{statusLabel(account)}</StatusLine>
                  {account.forwardAddress && <span className="badge">{t.forwardBadge}</span>}
                  {account.status === 'ERROR' && !account.forwardAddress && <span className="fix-pill">{t.fix}</span>}
                </span>
              </button>
            );
          })}
          {usage && limit && <div className="mailbox-usage">
            <span>{t.promoUsage(accounts.length, limit)}</span>
            <progress aria-label={t.promoUsage(accounts.length, limit)} value={Math.min(accounts.length, limit)} max={limit} />
          </div>}
          <button type="button" className="row row-accent" onClick={limitOffer ? () => onPromotion(limitOffer) : onAdd}>
            <span className="avatar avatar-add" aria-hidden="true"><Icon name="plus" size={18} /></span>
            <span className="row-text"><span className="row-title">{limitOffer ? t.promoLimit : t.connect}</span></span>
          </button>
        </Group>
      )}
      {offer && plan && <HomeOffer key={offer} placement={offer} plan={plan} onPromotion={onPromotion} />}
    </div>
  );
}
