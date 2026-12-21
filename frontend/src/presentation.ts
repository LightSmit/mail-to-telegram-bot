export type HomeStatus = 'added' | 'missed' | 'unknown' | 'unsupported';
type PresentationEvent = 'fullscreenChanged' | 'fullscreenFailed' | 'homeScreenAdded' | 'homeScreenChecked' | 'activated';
type EventHandler = () => void;

export interface PresentationApi {
  isVersionAtLeast?: (version: string) => boolean;
  isFullscreen?: boolean;
  requestFullscreen?: () => void;
  exitFullscreen?: () => void;
  addToHomeScreen?: () => void;
  checkHomeScreenStatus?: (callback: (status: string) => void) => void;
  onEvent?: (event: PresentationEvent, callback: EventHandler) => void;
  offEvent?: (event: PresentationEvent, callback: EventHandler) => void;
}

export function presentationCapabilities(app: PresentationApi, loaded: boolean) {
  let supported = false;
  try {
    supported = loaded && app.isVersionAtLeast?.('8.0') === true;
  } catch { /* older or unavailable client */ }
  return {
    fullscreen: supported && typeof app.requestFullscreen === 'function' && typeof app.exitFullscreen === 'function',
    home: supported && typeof app.addToHomeScreen === 'function' && typeof app.checkHomeScreenStatus === 'function',
  };
}

export function toggleFullscreen(app: PresentationApi): boolean {
  try {
    const method = app.isFullscreen ? app.exitFullscreen : app.requestFullscreen;
    if (!method) return false;
    method.call(app);
    return true;
  } catch { return false; }
}

export function addShortcut(app: PresentationApi): boolean {
  try {
    if (!app.addToHomeScreen) return false;
    app.addToHomeScreen();
    return true;
  } catch { return false; }
}

export function normalizeHomeStatus(status: string): HomeStatus {
  return status === 'added' || status === 'missed' || status === 'unsupported' ? status : 'unknown';
}

export function observePresentation(app: PresentationApi, event: PresentationEvent, handler: EventHandler): () => void {
  try { app.onEvent?.(event, handler); } catch { /* unsupported event */ }
  return () => {
    try { app.offEvent?.(event, handler); } catch { /* client closed */ }
  };
}

export function bindFullscreenLayout(app: PresentationApi, root: HTMLElement): () => void {
  const update = () => { root.dataset.mailFullscreen = String(app.isFullscreen === true); };
  update();
  return observePresentation(app, 'fullscreenChanged', update);
}
