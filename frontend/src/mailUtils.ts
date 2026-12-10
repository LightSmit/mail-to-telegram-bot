import { t } from './i18n'
import type { Request } from './api'

export type Folder = 'inbox' | 'sent';

export const MAIL_TIMEOUT_MS = 65000;

export async function readError(
    response: Response,
    fallback: string,
): Promise<string> {
    try {
        const body = await response.json();
        if (body && typeof body.error === 'string') return body.error;
    } catch {
        // Тело не JSON
    }

    return `${fallback} (HTTP ${response.status})`;
}

// Сегодня - время, в этом году - день и месяц, иначе - полная дата
export function formatListDate(millis?: number | null): string {
    if (!millis) return '';

    const date = new Date(millis);
    const now = new Date();

    if (date.toDateString() === now.toDateString()) {
        return date.toLocaleTimeString(t.locale, {
            hour: '2-digit',
            minute: '2-digit',
        });
    }

    if (date.getFullYear() === now.getFullYear()) {
        return date.toLocaleDateString(t.locale, {
            day: 'numeric',
            month: 'short',
        });
    }

    return date.toLocaleDateString(t.locale);
}

/** Поставить или снять звездочку. */
export async function setStar(
    request: Request,
    accountId: number,
    folder: Folder,
    uidValidity: number,
    uid: number,
    value: boolean,
): Promise<boolean> {
    try {
        const response = await request(
            `/accounts/${accountId}/messages/${uid}/star?folder=${folder}&v=${uidValidity}`,
            value ? 'POST' : 'DELETE',
        );

        return response.ok;
    } catch {
        return false;
    }
}