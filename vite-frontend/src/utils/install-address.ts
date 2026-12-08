/** Validate the host[:port] value consumed by the backend node install command. */
export function isValidInstallAddress(value: string): boolean {
  const input = value.trim();
  const match = input.match(/^(\[[0-9a-fA-F:.]+\]|[^\s:/?#]+)(?::(\d+))?$/);
  if (!match) return false;
  const host = match[1];
  const port = match[2];
  if (port && (Number(port) < 1 || Number(port) > 65535)) return false;
  if (host.startsWith('[')) {
    try {
      // URL.hostname canonicalizes expanded IPv6 forms; only use it as a parser,
      // because canonical spelling need not match the administrator's input.
      return new URL(`http://${host}`).hostname.startsWith('[');
    } catch { return false; }
  }
  if (/^\d+(?:\.\d+){3}$/.test(host)) {
    return host.split('.').every(part => Number(part) <= 255);
  }
  return host === 'localhost' || /^(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\.)*[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$/.test(host);
}
