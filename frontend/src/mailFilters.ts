export interface MailFilters {
    paused: boolean;
    skipBulk: boolean;
    blockedSenders: string[];
    blockedSubjectWords: string[];
    allowedSenders: string[];
    // Конец паузы (мс UTC); null - пока не выключат
    pausedUntil?: number | null;
    // Письма ящика приходят без звука
    silent?: boolean;
    // Важные отправители
    vipSenders?: string[];
}

/** Пауза действует сейчас. */
export function isPaused(filters?: MailFilters | null, now = Date.now()): boolean {
    return Boolean(filters?.paused) &&
        (filters?.pausedUntil == null || now < filters.pausedUntil);
}

/** Дополняет недостающие поля значениями по умолчанию. */
export function withDefaults(filters?: Partial<MailFilters> | null): MailFilters {
    return {
        paused: filters?.paused ?? false,
        skipBulk: filters?.skipBulk ?? false,
        blockedSenders: filters?.blockedSenders ?? [],
        blockedSubjectWords: filters?.blockedSubjectWords ?? [],
        allowedSenders: filters?.allowedSenders ?? [],
        pausedUntil: filters?.pausedUntil ?? null,
        silent: filters?.silent ?? false,
        vipSenders: filters?.vipSenders ?? [],
    };
}