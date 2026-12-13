/**
 * 全局亮/暗主题。
 *
 * 颜色全部来自 index.css / tailwind-theme.css 里的 CSS 变量，切换时只改 <html data-theme>，
 * 所有页面（含原生 USB 采集预览页）跟着变：原生页读的是同一个设置，由 AndroidBridge.setTheme 同步。
 */
export type ThemeMode = 'dark' | 'light';

const STORAGE_KEY = 'anfang-theme';
const EVENT = 'anfang-theme-change';

export function getTheme(): ThemeMode {
  if (typeof window === 'undefined') return 'dark';
  try {
    const stored = window.localStorage.getItem(STORAGE_KEY);
    if (stored === 'light' || stored === 'dark') return stored;
  } catch {
    // localStorage 不可用时走原生兜底
  }
  try {
    const native = window.AndroidBridge?.theme?.();
    if (native === 'light' || native === 'dark') return native;
  } catch {
    // 浏览器里没有原生方法
  }
  return 'dark';
}

/** 把主题落到 <html> 上，并通知原生侧（USB 采集预览页）。 */
export function applyTheme(mode: ThemeMode) {
  if (typeof document === 'undefined') return;
  const root = document.documentElement;
  root.dataset.theme = mode;
  root.style.colorScheme = mode;
  try {
    window.AndroidBridge?.setTheme?.(mode);
  } catch {
    // 原生方法不存在时忽略（浏览器里跑就是这种情况）
  }
}

export function setTheme(mode: ThemeMode) {
  try {
    window.localStorage.setItem(STORAGE_KEY, mode);
  } catch {
    // 无痕模式下写不进去，本次仍然生效
  }
  applyTheme(mode);
  window.dispatchEvent(new Event(EVENT));
}

/** 首屏渲染前调用，避免先闪一下深色。 */
export function bootstrapTheme() {
  applyTheme(getTheme());
}

export function subscribeTheme(fn: () => void): () => void {
  window.addEventListener(EVENT, fn);
  return () => window.removeEventListener(EVENT, fn);
}