// EXPORTS: asset, sleep, isValidIPv4, ipPrefix, rangePrefix, clamp

const RAW_BASE = import.meta.env.MIAODA_CLIENT_BASE_PATH || import.meta.env.BASE_URL || '/';
const BASE = RAW_BASE.replace(/\/$/, '') + '/';

export function asset(path: string): string {
  return `${BASE}${path.replace(/^\//, '')}`;
}

export function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => {
    window.setTimeout(resolve, ms);
  });
}

export function isValidIPv4(value: string): boolean {
  const parts = value.split('.');
  if (parts.length !== 4) return false;
  return parts.every((part) => {
    if (!/^\d{1,3}$/.test(part)) return false;
    const n = Number(part);
    return n >= 0 && n <= 255 && String(n) === part.replace(/^0(?=\d)/, '');
  });
}

export function ipPrefix(ip: string): string {
  return ip.split('.').slice(0, 3).join('.');
}

export function rangePrefix(range: string): string {
  const match = range.match(/(\d{1,3}\.\d{1,3}\.\d{1,3})\.\d{1,3}/);
  return match ? match[1] : '192.168.1';
}

export function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}