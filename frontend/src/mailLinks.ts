import { openLink, openTelegramLink } from './telegram'

// Относительные пути нельзя разрешать относительно адреса Mini App.
function destination(raw: string): URL | null {
  let value = raw.trim();
  if (!value || /[\r\n\t\\]/.test(value)) return null;
  if (value.startsWith('//')) value = 'https:' + value;
  if (/^(?:www\.|t\.me\/)/i.test(value)) value = 'https://' + value;
  if (!/^(?:https?:\/\/[^/\s]|mailto:[^?]|tel:\+?\d)/i.test(value)) return null;
  try {
    const url = new URL(value);
    if (url.username || url.password) return null;
    return url;
  } catch {
    return null;
  }
}

export function openMailLink(raw: string) {
  const url = destination(raw);
  if (!url) return;
  if (url.protocol === 'https:' && url.host === 't.me') openTelegramLink(url.href);
  else openLink(url.href);
}

type Part = { text: string; href?: string };

// Оставляем скобки в URL, если это часть адреса, и убираем обрамление из текста.
function withoutPunctuation(value: string) {
  let end = value.length;
  let extra = 0;
  for (const char of value) {
    if (char === '(') extra--;
    if (char === ')') extra++;
  }
  while (end > 0) {
    const ch = value[end - 1];
    if (ch === ')' && extra > 0) extra--;
    else if (!'.,;:!?…'.includes(ch)) break;
    end--;
  }
  return value.slice(0, end);
}

export function mailParts(text: string): Part[] {
  const pattern = /(?:^|[\s(<[{"'«“„])((?:https?:\/\/|www\.|t\.me\/)[^\s<>"'«»“”\]{}]+)/gi;
  const parts: Part[] = [];
  let start = 0;
  for (const match of text.matchAll(pattern)) {
    const label = withoutPunctuation(match[1]);
    const url = destination(label);
    if (!url) continue;
    const at = match.index + match[0].length - match[1].length;
    if (at > start) parts.push({ text: text.slice(start, at) });
    parts.push({ text: label, href: url.href });
    start = at + label.length;
  }
  if (start < text.length) parts.push({ text: text.slice(start) });
  return parts;
}

// Обрабатываем только текстовые узлы. Подпись ссылки не заменяет настоящий href.
export function linkifyMail(doc: Document) {
  const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
  const nodes: Text[] = [];
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    if (node.parentElement?.closest('a, style, script, textarea, title')) continue;
    if (/(?:https?:\/\/|www\.|t\.me\/)/i.test(node.nodeValue ?? '')) nodes.push(node as Text);
  }
  for (const node of nodes) {
    const parts = mailParts(node.data);
    if (!parts.some(part => part.href)) continue;
    const fragment = doc.createDocumentFragment();
    for (const part of parts) {
      if (!part.href) {
        fragment.append(part.text);
        continue;
      }
      const link = doc.createElement('a');
      link.textContent = part.text;
      link.href = part.href;
      link.rel = 'noopener noreferrer';
      fragment.append(link);
    }
    node.replaceWith(fragment);
  }
}

export type MailTarget = { label: string; url: URL | null };

export function mailTarget(link: Element): MailTarget {
  const label = link.textContent?.trim() || link.querySelector('img')?.getAttribute('alt') || '';
  const url = destination(link.getAttribute('href') ?? '');
  const text = label.replace(/\s+/g, ' ').trim();
  return { label: text === url?.href ? '' : text.slice(0, 100), url };
}

export function mailTargets(doc: Document): MailTarget[] {
  const seen = new Set<string>();
  const items: MailTarget[] = [];
  for (const anchor of Array.from(doc.querySelectorAll('a'))) {
    const item = mailTarget(anchor);
    if (!item.url && !item.label) continue;
    const key = item.url?.href || 'missing:' + item.label;
    if (seen.has(key)) continue;
    seen.add(key);
    items.push(item);
  }
  return items;
}
