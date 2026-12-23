import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import WebApp from './twa'
import App from './App.tsx'
import { telegramScriptLoaded } from './telegram'
import { bindFullscreenLayout, type PresentationApi } from './presentation'
import { lang } from './i18n'
import { PrivacyGate } from './Privacy'
import { startPrivacy } from './privacyLock'
import './index.css'
import './controls.css'
import './details.css'
import './surfaces.css'
import './admin.css'
import './presentation.css'
import './design-system.css'
import './navigation-motion.css'
import './sheet-motion.css'
import './context-actions.css'
import './mail-swipe.css'
import './stabilization.css'
import './controls'

document.documentElement.lang = lang;

// Вызываем методы Telegram, только если официальный скрипт загрузился
if (telegramScriptLoaded) {
  WebApp.ready();
  WebApp.expand();
  bindFullscreenLayout(WebApp as unknown as PresentationApi, document.documentElement);

  // Светлая или темная тема Telegram: от нее зависит оттенок фирменного цвета
  const applyScheme = () => {
    document.documentElement.dataset.tgScheme = WebApp.colorScheme;
    // В темной теме у приложения своя палитра: красим шапку и низ Telegram в те же цвета
    if (WebApp.colorScheme !== 'light') {
      const colors = WebApp as unknown as Record<string, ((color: string) => void) | undefined>;
      try {
        colors.setHeaderColor?.call(WebApp, '#0b1320');
        colors.setBackgroundColor?.call(WebApp, '#0b1320');
        colors.setBottomBarColor?.call(WebApp, '#152030');
      } catch {
        // старый клиент Telegram: оставляем его цвета
      }
    }
  };
  applyScheme();
  WebApp.onEvent('themeChanged', applyScheme);
}

startPrivacy();

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <PrivacyGate><App /></PrivacyGate>
  </StrictMode>,
)