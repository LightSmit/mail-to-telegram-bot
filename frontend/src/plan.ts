export type PlanId = 'FREE' | 'PRO' | 'BUSINESS';

export interface Offer {
    id: string;
    plan: PlanId;
    period: 'month' | 'year';
    stars: number;
}

export interface PlanInfo {
    billingEnabled: boolean;
    plan: PlanId;
    expiresAt?: number | null;
    lifetime: boolean;
    recurring: boolean;
    trial: boolean;
    admin: boolean;
    maxMailboxes: number;
    offers: Offer[];
    trialAvailable?: boolean;
    trialDays?: number;
    renewalCancelled?: boolean;
}

/** Доступны ли возможности платного тарифа. */
export const hasPro = (info: PlanInfo | null): boolean =>
    !info || info.plan !== 'FREE';