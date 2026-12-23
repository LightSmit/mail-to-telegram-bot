import { useLayoutEffect, useRef, useState } from 'react'
import { t } from './i18n'
import WebApp from './twa'
import { MailLinkPanel } from './MailLinkPanel'
import { linkifyMail, mailParts, mailTarget, mailTargets, openMailLink, type MailTarget } from './mailLinks'

export function MailText({ text, caution = false }: { text: string; caution?: boolean }) {
  const [review, setReview] = useState<MailTarget | null>(null);
  return (
    <div className="message-body">
      {review && <MailLinkPanel items={[review]} dismiss={() => setReview(null)} />}
      {mailParts(text.replace(/^(?:[ \t]*\r?\n)+/, '')).map(({ text: label, href }, i) => href ? (
        <a
          key={i}
          href={href}
          style={{ color: 'var(--link)' }}
          rel="noopener noreferrer"
          target="_blank"
          onClick={event => {
            event.preventDefault();
            if (caution) {
              setReview({ label: '', url: new URL(href) });
              return;
            }
            openMailLink(href);
          }}
        >{label}</a>
      ) : label)}
    </div>
  );
}

function followLink(event: MouseEvent, caution: boolean, show: (items: MailTarget[]) => void) {
  // У элементов iframe свой конструктор Element.
  const target = event.target as Node | null;
  const element = target?.nodeType === 1 ? target as Element : target?.parentElement;
  const link = element?.closest('a');
  if (!link) return;
  event.preventDefault();
  const item = mailTarget(link);
  // On iOS, let the user open the address with a gesture in the main document.
  if (caution || !item.url || WebApp.platform === 'ios' || /iPhone|iPad|iPod/.test(navigator.userAgent)) {
    show([item]);
    return;
  }
  try {
    openMailLink(item.url.href);
  } catch {
    show([item]);
  }
}

// Only remove empty opening lines in simple mail. Never rewrite a link or a formatted block.
function trimOpening(body: HTMLElement) {
  const blanks: ChildNode[] = [];
  let node: ChildNode | null = body.firstChild;
  for (let step = 0; node && step < 80; step++) {
    if (node.nodeType === 3 && node.textContent?.trim()) break;
    if (node.nodeType === 1) {
      const element = node as Element;
      if (element.matches('div,p,span')) {
        if (element.firstChild) {
          node = element.firstChild;
          continue;
        }
      } else if (!element.matches('br')) break;
    }
    blanks.push(node);
    while (node && !node.nextSibling && node.parentElement !== body) node = node.parentElement;
    node = node?.nextSibling ?? null;
  }
  if (!node || !body.textContent?.trim()) return;
  for (const blank of blanks) {
    let parent = blank.parentElement;
    blank.remove();
    while (parent && parent !== body && !parent.hasChildNodes() && parent.matches('div,p,span')) {
      const empty: HTMLElement = parent;
      parent = empty.parentElement;
      empty.remove();
    }
  }
}

// Есть ли в письме внешние картинки (ими рассылки отслеживают открытие)
const REMOTE_IMAGES = /(<img[^>]+src\s*=\s*["']?https?:|url\(\s*["']?https?:|background\s*=\s*["']?https?:)/i;

/**
 * HTML письма в закрытой рамке: скрипты не выполняются (sandbox без allow-scripts),
 * внешние картинки и шрифты блокирует CSP, пока пользователь их не разрешит.
 * Ссылки открываются снаружи. Широкие письма уменьшаются по ширине экрана.
 */
export function MailHtml({ html, caution = false }: { html: string; caution?: boolean }) {
  const frame = useRef<HTMLIFrameElement>(null);
  const [links, setLinks] = useState<{ html: string; items: MailTarget[] } | null>(null);
  const [hasLinks, setHasLinks] = useState(false);
  const [images, setImages] = useState(false);
  const [height, setHeight] = useState(200);
  const hasRemote = REMOTE_IMAGES.test(html);
  // Only adapt simple messages. Preserve branding, artwork and explicit colour pairs.
  const adapt = !/<(?:style|link|img|picture|svg|video|table|canvas|object)\b|\s(?:bgcolor|background|color|text|link|vlink|alink|fill|stroke)\s*=|(?:color|background(?:-[a-z-]+)?|filter|shadow)\s*:|(?:gradient|url)\s*\(/i.test(html);

  const imgSrc = images ? 'data: https: http:' : 'data:';
  const doc = `<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src ${imgSrc}; style-src 'unsafe-inline'; font-src data:">
<meta name="viewport" content="width=device-width, initial-scale=1">
<base target="_blank">
<style>
html,body{margin:0;padding:0;background:#fff;color:#1b1f24;}
body{padding:12px;font:15px/1.45 -apple-system,Roboto,'Segoe UI',sans-serif;overflow-wrap:anywhere;}
img{max-width:100%;height:auto;}
${!images ? `img:not([src^="data:"]){visibility:hidden!important;}` : ''}
a{color:#1a73e8;}
a{cursor:pointer;}
${adapt ? `body > :first-child { margin-block-start: 0; }
@media (prefers-color-scheme: dark) {
  html,body { background:#152030; color:#f5f7fa; }
  a,a:visited { color:#91caff; }
  blockquote { border-inline-start:2px solid #496385; margin-inline:0; padding-inline-start:12px; }
}` : ''}
</style></head><body>${html}</body></html>`;

  useLayoutEffect(() => {
    const element = frame.current;
    if (!element) return;
    let current: Document | undefined;
    let linked = false;
    let observer: ResizeObserver | undefined;
    let pending = 0;

    const onLink = (event: MouseEvent) => followLink(event, caution, items => setLinks({ html, items }));

    const measure = () => {
      pending = 0;
      const document = element.contentDocument;
      if (!document?.body) return;
      const body = document.body;
      // Широкое письмо (600-800px) уменьшаем по ширине рамки, а не прокручиваем вбок
      body.style.removeProperty('zoom');
      const available = element.clientWidth;
      if (available <= 0) return;
      const wide = document.documentElement.scrollWidth;
      if (wide > available + 4) body.style.setProperty('zoom', String(available / wide));
      const bounds = body.getBoundingClientRect();
      const zoom = wide > available + 4 ? available / wide : 1;
      const nextHeight = Math.max(58, Math.ceil(Math.max(bounds.bottom, body.scrollHeight * zoom)) + 4);
      setHeight(previous => Math.abs(previous - nextHeight) > 2 ? nextHeight : previous);
    };
    const fit = () => {
      if (!pending) pending = window.requestAnimationFrame(measure);
    };

    const detach = () => {
      current?.removeEventListener('click', onLink, { capture: true });
      current?.removeEventListener('load', fit, { capture: true });
      observer?.disconnect();
      current = undefined;
    };

    const attach = () => {
      const next = element.contentDocument;
      if (!next?.body) return;
      if (next !== current) {
        detach();
        current = next;
        linked = false;
        next.addEventListener('click', onLink, { capture: true });
        next.addEventListener('load', fit, { capture: true });
        if (typeof ResizeObserver !== 'undefined') {
          observer = new ResizeObserver(fit);
          observer.observe(next.body);
        }
      }
      if (!linked && next.readyState !== 'loading') {
        if (!images) {
          for (const image of next.body.querySelectorAll<HTMLImageElement>('img')) {
            const src = (image.getAttribute('src') ?? '').trim();
            if (/^data:/i.test(src) && !image.hasAttribute('srcset')) continue;
            if (image.getAttribute('width') === '1' || image.getAttribute('height') === '1') {
              image.remove();
              continue;
            }
            const placeholder = next.createElement('span');
            placeholder.textContent = t.showImages;
            placeholder.style.cssText = 'display:block;box-sizing:border-box;max-width:100%;height:auto;min-height:0;margin:4px 0;padding:8px;text-align:center;color:#475569;background:#eef2f6;border-radius:6px;font:12px/1.4 sans-serif;white-space:normal;overflow-wrap:anywhere';
            image.replaceWith(placeholder);
          }
        }
        trimOpening(next.body);
        linkifyMail(next);
        setHasLinks(!!next.body.querySelector('a'));
        linked = true;
      }
      fit();
    };

    // srcDoc может загрузиться до эффекта. При показе картинок документ меняется.
    element.addEventListener('load', attach);
    const initial = window.requestAnimationFrame(attach);
    window.addEventListener('resize', fit);
    return () => {
      window.cancelAnimationFrame(initial);
      if (pending) window.cancelAnimationFrame(pending);
      element.removeEventListener('load', attach);
      window.removeEventListener('resize', fit);
      detach();
    };
  }, [doc, adapt, html, caution, images]);

  return (
    <div className="mail-html">
      {((hasRemote && !images) || hasLinks) && (
        <div className="mail-url-tools">
          {hasRemote && !images && (
            <button type="button" className="link-button" onClick={() => setImages(true)}>
              {t.showImages}
            </button>
          )}
          {hasLinks && (
            <button type="button" className="link-button" aria-haspopup="dialog" onClick={() => {
              const current = frame.current?.contentDocument;
              const items = current ? mailTargets(current) : [];
              setLinks({ html, items: items.length ? items : [{ label: '', url: null }] });
            }}>{t.mailUrls}</button>
          )}
        </div>
      )}
      {links?.html === html && <MailLinkPanel items={links.items} dismiss={() => setLinks(null)} />}
      <iframe
        ref={frame}
        title={t.emailContent}
        className={adapt ? 'mail-html-frame mail-adaptive' : 'mail-html-frame'}
        // Без allow-scripts код письма не выполняется; allow-same-origin нужен, чтобы
        // подогнать высоту и перехватить ссылки
        sandbox="allow-same-origin"
        srcDoc={doc}
        style={{ height }}
      />
    </div>
  );
}
