import { useEffect, useRef, useState } from 'react'
import { lang } from '../i18n'
import WebApp from '../twa'
import { telegramScriptLoaded } from '../telegram'
import { addShortcut, normalizeHomeStatus, observePresentation, presentationCapabilities, toggleFullscreen, type HomeStatus, type PresentationApi } from '../presentation'
import { Group, Row } from '../ui'

const app = WebApp as unknown as PresentationApi;
const ru = lang === 'ru';

export function PresentationSettings() {
  const { fullscreen, home } = presentationCapabilities(app, telegramScriptLoaded);
  const [expanded, setExpanded] = useState(() => app.isFullscreen === true);
  const [pending, setPending] = useState(false);
  const [status, setStatus] = useState<HomeStatus>('unknown');
  const [message, setMessage] = useState('');
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const busy = useRef(false);

  useEffect(() => {
    if (!fullscreen && !home) return;
    let active = true;
    const clearPending = () => {
      busy.current = false;
      if (timer.current !== null) clearTimeout(timer.current);
      timer.current = null;
      if (active) setPending(false);
    };
    const updateFullscreen = () => {
      if (!active) return;
      setExpanded(app.isFullscreen === true);
      clearPending();
      setMessage('');
    };
    const failed = () => {
      if (!active) return;
      clearPending();
      setMessage(ru ? 'Telegram не смог изменить режим экрана.' : 'Telegram could not change the screen mode.');
    };
    let confirmedAdded = false;
    const check = () => {
      if (!home) return;
      try {
        app.checkHomeScreenStatus?.(value => {
          if (active && !confirmedAdded) setStatus(normalizeHomeStatus(value));
        });
      } catch {
        if (active) setStatus('unsupported');
      }
    };
    const added = () => {
      if (!active) return;
      confirmedAdded = true;
      setStatus('added');
      setMessage('');
    };
    const cleanups = [
      observePresentation(app, 'fullscreenChanged', updateFullscreen),
      observePresentation(app, 'fullscreenFailed', failed),
      observePresentation(app, 'homeScreenAdded', added),
      observePresentation(app, 'activated', check),
    ];
    // Client callbacks may be synchronous. Run the initial check outside the effect body.
    const initial = setTimeout(check, 0);
    return () => {
      active = false;
      clearTimeout(initial);
      clearPending();
      cleanups.forEach(off => off());
    };
  }, [fullscreen, home]);

  if (!fullscreen && !home) return null;

  const changeFullscreen = () => {
    if (busy.current) return;
    busy.current = true;
    setPending(true);
    setMessage('');
    timer.current = setTimeout(() => {
      busy.current = false;
      timer.current = null;
      setPending(false);
      setExpanded(app.isFullscreen === true);
      setMessage(ru ? 'Если режим не изменился, проверьте версию Telegram.' : 'If the mode did not change, check your Telegram version.');
    }, 3500);
    if (!toggleFullscreen(app)) {
      if (timer.current !== null) clearTimeout(timer.current);
      timer.current = null;
      busy.current = false;
      setPending(false);
      setMessage(ru ? 'Полноэкранный режим недоступен.' : 'Fullscreen is unavailable.');
    }
  };

  const shortcut = () => {
    setMessage(ru ? 'Подтвердите добавление ярлыка, если Telegram предложит это сделать.' : 'Confirm the shortcut if Telegram prompts you.');
    if (!addShortcut(app)) setMessage(ru ? 'Добавление ярлыка недоступно.' : 'Adding a shortcut is unavailable.');
  };

  return (
    <Group title={ru ? 'Отображение' : 'Display'} footer={ru ? 'Эти возможности зависят от версии и платформы Telegram.' : 'Availability depends on your Telegram version and platform.'}>
      {fullscreen && <Row title={expanded ? (ru ? 'Выйти из полноэкранного режима' : 'Exit fullscreen') : (ru ? 'Полноэкранный режим' : 'Fullscreen')}
        subtitle={pending ? (ru ? 'Переключаем…' : 'Switching…') : undefined}
        onClick={pending ? undefined : changeFullscreen} accent />}
      {home && <Row title={status === 'added' ? (ru ? 'Ярлык добавлен' : 'Shortcut added') : (ru ? 'Добавить на главный экран' : 'Add to home screen')}
        subtitle={status === 'unsupported' ? (ru ? 'Недоступно на этом устройстве' : 'Unavailable on this device') : undefined}
        onClick={status === 'added' || status === 'unsupported' ? undefined : shortcut} accent />}
      {message && <Row title={<span role="status">{message}</span>} />}
    </Group>
  );
}
