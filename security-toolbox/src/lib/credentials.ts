// EXPORTS: ICredential, listCreds, saveCred, removeCred, touchCred, addCred, updateCred, getLastAuth, setLastAuth, getIsapiAuth, setIsapiAuth, authCandidates, DEFAULT_CREDS

export interface ICredential {
  id: string;
  label: string;
  user: string;
  pass: string;
  hits: number;
  at: number;
}

/** 安防行业最常见的出厂/工程默认账号，用于首次试连。 */
export const DEFAULT_CREDS: { label: string; user: string; pass: string }[] = [
  { label: '海康默认', user: 'admin', pass: 'admin' },
  { label: '海康激活', user: 'admin', pass: 'hik12345' },
  { label: '大华默认', user: 'admin', pass: 'admin12345' },
  { label: '通用弱口令', user: 'admin', pass: '12345' },
  { label: '宇视默认', user: 'admin', pass: 'admin' },
  { label: '空密码', user: 'admin', pass: '' },
];

const KEY = 'anfang.credentials.v1';

function read(): ICredential[] {
  try {
    const raw = window.localStorage.getItem(KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as ICredential[];
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function write(list: ICredential[]) {
  try {
    window.localStorage.setItem(KEY, JSON.stringify(list.slice(0, 30)));
  } catch {
    // 存储不可用时静默失败
  }
}

export function listCreds(): ICredential[] {
  return read().sort((a, b) => b.hits - a.hits || b.at - a.at);
}

export function saveCred(user: string, pass: string, label?: string): ICredential[] {
  const name = (label || '').trim();
  const current = read().filter((item) => !(item.user === user && item.pass === pass));
  const next: ICredential[] = [
    {
      id: `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      label: name || user,
      user,
      pass,
      hits: 1,
      at: Date.now(),
    },
    ...current,
  ];
  write(next);
  return listCreds();
}

export function removeCred(id: string): ICredential[] {
  const next = read().filter((item) => item.id !== id);
  write(next);
  return listCreds();
}

export function touchCred(id: string): ICredential[] {
  const next = read().map((item) => (item.id === id ? { ...item, hits: item.hits + 1, at: Date.now() } : item));
  write(next);
  return listCreds();
}
/** 新增一条自定义常用密码（用户名默认 admin）。 */
export function addCred(input: { label?: string; user?: string; pass: string }): ICredential[] {
  const user = (input.user ?? 'admin').trim() || 'admin';
  const pass = input.pass ?? '';
  const current = read().filter((item) => !(item.user === user && item.pass === pass));
  const next: ICredential[] = [
    {
      id: `c-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      label: (input.label ?? '').trim() || `${user}${pass ? '/••••' : ''}`,
      user,
      pass,
      hits: 0,
      at: Date.now(),
    },
    ...current,
  ];
  write(next);
  return listCreds();
}

/** 修改已有条目的名称 / 用户名 / 密码。 */
export function updateCred(id: string, patch: { label?: string; user?: string; pass?: string }): ICredential[] {
  const next = read().map((item) =>
    item.id === id
      ? {
          ...item,
          label: patch.label !== undefined ? patch.label.trim() || item.label : item.label,
          user: patch.user !== undefined ? patch.user.trim() || 'admin' : item.user,
          pass: patch.pass !== undefined ? patch.pass : item.pass,
        }
      : item,
  );
  write(next);
  return listCreds();
}

const AUTH_KEY = 'anfang.lastauth.v1';

type AuthMap = Record<string, { user: string; pass: string; at: number }>;

function readAuth(): AuthMap {
  try {
    const raw = window.localStorage.getItem(AUTH_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as AuthMap;
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
}

/** 某台设备上次成功的账号，进预览页时优先使用。 */
export function getLastAuth(ip: string): { user: string; pass: string } | null {
  const map = readAuth();
  const hit = map[ip];
  return hit ? { user: hit.user, pass: hit.pass } : null;
}

export function setLastAuth(ip: string, user: string, pass: string) {
  if (!ip) return;
  const map = readAuth();
  map[ip] = { user, pass, at: Date.now() };
  try {
    window.localStorage.setItem(AUTH_KEY, JSON.stringify(map));
  } catch {
    // 存储不可用时忽略，不影响本次连接
  }
}


const ISAPI_KEY = 'anfang.isapiauth.v1';

/**
 * 海康 ISAPI 验证通过的管理员账号，单独存一份。
 * 原因：ONVIF 账号（如 admin/qwert12345）与设备管理员（admin/qwert147258）常是两套密码，
 * 混用会把 ISAPI 密码冲掉，导致下次进预览读不到参数。
 */
export function getIsapiAuth(ip: string): { user: string; pass: string } | null {
  try {
    const raw = window.localStorage.getItem(ISAPI_KEY);
    if (!raw) return null;
    const map = JSON.parse(raw) as AuthMap;
    const hit = map[ip];
    return hit ? { user: hit.user, pass: hit.pass } : null;
  } catch {
    return null;
  }
}

export function setIsapiAuth(ip: string, user: string, pass: string) {
  if (!ip || !pass) return;
  try {
    const raw = window.localStorage.getItem(ISAPI_KEY);
    const map = raw ? (JSON.parse(raw) as AuthMap) : {};
    map[ip] = { user, pass, at: Date.now() };
    window.localStorage.setItem(ISAPI_KEY, JSON.stringify(map));
  } catch {
    // 存储不可用时忽略
  }
}

/**
 * 自动登录候选：上次成功账号 → 常用密码库 → 出厂弱口令。
 * 去重后最多返回 limit 组，避免把设备锁死。
 */
export function authCandidates(ip: string, limit = 4): { user: string; pass: string; label: string }[] {
  const list: { user: string; pass: string; label: string }[] = [];
  const seen = new Set<string>();
  const push = (user: string, pass: string, label: string) => {
    const key = `${user}\u0000${pass}`;
    if (seen.has(key)) return;
    seen.add(key);
    list.push({ user, pass, label });
  };

  const isapi = getIsapiAuth(ip);
  if (isapi) push(isapi.user, isapi.pass, 'ISAPI 管理员');
  const last = getLastAuth(ip);
  if (last) push(last.user, last.pass, '上次成功');
  listCreds().forEach((item) => {
    // 早期自动保存的条目把 label 写成了用户名或 "admin/••••"，不算有效备注
    const raw = (item.label || '').trim();
    const auto = raw === item.user || raw === `${item.user}${item.pass ? '/••••' : ''}`;
    push(item.user, item.pass, auto ? '' : raw);
  });
  DEFAULT_CREDS.forEach((item) => push(item.user, item.pass, item.label));
  return list.slice(0, Math.max(1, limit));
}
