import type { PlanInfo, PlanId } from './plan'

export const PROMOTION_TARGET = {
  home_pro: 'PRO',
  home_trial: 'PRO',
  home_business: 'BUSINESS',
  limit_pro: 'PRO',
  limit_business: 'BUSINESS',
  search: 'PRO',
  filters: 'PRO',
  mail: 'PRO',
  group: 'BUSINESS',
} as const satisfies Record<string, PlanId>;

export type Promotion = keyof typeof PROMOTION_TARGET;

export function eligibleOffer(info: PlanInfo | null, target: PlanId): boolean {
  return !!info?.billingEnabled && !info.admin && info.offers.some(offer => offer.plan === target)
    && (target === 'PRO' ? info.plan === 'FREE' : info.plan !== 'BUSINESS');
}

export function homePromotion(info: PlanInfo | null, count: number): Promotion | null {
  if (count < 1 || !info) return null;
  if (eligibleOffer(info, 'PRO')) return info.trialAvailable && (info.trialDays ?? 0) > 0 ? 'home_trial' : 'home_pro';
  if (info.plan === 'PRO' && eligibleOffer(info, 'BUSINESS')) return 'home_business';
  return null;
}

export function limitPromotion(info: PlanInfo | null, count: number): Promotion | null {
  if (!info || info.maxMailboxes <= 0 || count < info.maxMailboxes) return null;
  if (eligibleOffer(info, 'PRO')) return 'limit_pro';
  if (eligibleOffer(info, 'BUSINESS')) return 'limit_business';
  return null;
}

export function showUsage(info: PlanInfo | null, count: number): boolean {
  return !!info?.billingEnabled && !info.admin && info.maxMailboxes > 0
    && count / info.maxMailboxes >= 0.8;
}
