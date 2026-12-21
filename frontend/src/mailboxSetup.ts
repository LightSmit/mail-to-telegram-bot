/** Match the server's MailHostPolicy hostname rules; public IP validation stays on the server. */
export function normalizeImapHost(raw: string): string | null {
  const host = raw.trim().replace(/\.+$/, '').toLowerCase();
  return /^(?=.{4,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(host) ? host : null;
}

export function emailDomain(email: string): string {
  return (email.trim().split('@')[1] ?? '').toLowerCase();
}
