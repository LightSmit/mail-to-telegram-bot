const KEY = 'sky';

/** Включен ли фон (запоминается на устройстве). */
export function loadSkyEnabled(): boolean {
    try {
        return localStorage.getItem(KEY) !== 'off';
    } catch {
        return true;
    }
}

export function saveSkyEnabled(enabled: boolean): void {
    try {
        localStorage.setItem(KEY, enabled ? 'on' : 'off');
    } catch {
        // Хранилище недоступно: настройка действует до закрытия приложения
    }
}