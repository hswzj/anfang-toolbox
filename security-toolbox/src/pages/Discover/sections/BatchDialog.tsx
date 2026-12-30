import { useEffect, useMemo, useState, type FocusEvent } from 'react';
import {
  CheckCircle2,
  CircleDashed,
  KeyRound,
  Loader2,
  Network,
  ShieldCheck,
  TriangleAlert,
  XCircle,
} from 'lucide-react';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import type { ICamera } from '@/data/devices';
import { DEFAULT_CREDS, getIsapiAuth, getLastAuth, listCreds } from '@/lib/credentials';
import { hasNative, nativeBatch, nativeWifiInfo, subscribeNative } from '@/lib/native';
import { ipPrefix, isValidIPv4 } from '@/lib/net';
import { cn } from '@/lib/utils';

export type BatchMode = 'activate' | 'ip' | 'password';

interface BatchDialogProps {
  mode: BatchMode;
  devices: ICamera[];
  onClose: () => void;
}

type RowState = 'waiting' | 'running' | 'ok' | 'fail';
interface RowInfo {
  state: RowState;
  message: string;
}

const META: Record<BatchMode, { title: string; desc: string; startLabel: string }> = {
  activate: {
    title: '批量激活',
    desc: '为未激活的海康摄像头统一设置管理员密码（仅海康支持 ISAPI 激活）',
    startLabel: '开始激活',
  },
  ip: {
    title: '批量修改 IP',
    desc: '按起始 IP 顺序为海康摄像头分配新地址；写入后设备会自动重启，约 20–60 秒生效',
    startLabel: '开始修改 IP',
  },
  password: {
    title: '批量修改密码',
    desc: '批量修改海康摄像头管理员密码；改完自动用新密码回连校验',
    startLabel: '开始修改密码',
  },
};

const ipValue = (ip: string) =>
  ip.split('.').reduce((sum, part) => sum * 256 + (Number(part) || 0), 0);

function passwordIssue(value: string, label: string): string {
  if (value.length < 8 || value.length > 16) return `${label}需为 8–16 位`;
  const categories = [/[a-z]/, /[A-Z]/, /\d/, /[^a-zA-Z0-9]/].filter((rule) => rule.test(value)).length;
  if (categories < 2) return `${label}需至少包含大小写字母、数字、符号中的两种`;
  return '';
}

const labelClass = 'mb-1 block font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground';
const inputClass = 'h-10 bg-card font-mono text-sm';

/** 默认起始 IP：取所选设备里最大 IP 的下一个，并避开所选设备/手机自身地址，避免 IP 冲突。 */
function suggestStartIp(devices: ICamera[]): string {
  if (devices.length === 0) return '192.168.1.200';
  const prefix = ipPrefix(devices[0].ip);
  const taken = new Set(devices.map((item) => item.ip));
  const phoneIp = hasNative() ? nativeWifiInfo()?.ip : '';
  if (phoneIp) taken.add(phoneIp);
  const sorted = [...devices].sort((a, b) => ipValue(a.ip) - ipValue(b.ip));
  let next = (Number(sorted[sorted.length - 1].ip.split('.')[3]) || 0) + 1;
  if (next > 254) next = 2;
  while (next <= 254 && taken.has(`${prefix}.${next}`)) next += 1;
  if (next > 254) return `${prefix}.200`;
  return `${prefix}.${next}`;
}

/** 手机键盘弹出时把当前输入框滚到可见区域，避免被键盘遮住。 */
function scrollFocusedIntoView(event: FocusEvent<HTMLInputElement>) {
  const target = event.currentTarget;
  window.setTimeout(() => {
    try {
      target.scrollIntoView({ block: 'center', behavior: 'smooth' });
    } catch {
      target.scrollIntoView();
    }
  }, 280);
}

/** 聚焦时全选内容：默认 IP/掩码等预填值可直接覆盖重输，不用先删一遍。 */
function selectOnFocus(event: FocusEvent<HTMLInputElement>) {
  event.currentTarget.select();
  scrollFocusedIntoView(event);
}

/** IP 类输入：调起数字键盘（带小数点），并关掉拼音/自动纠错，避免中文输入法把 IP 变成拼音。 */
const ipInputProps = {
  inputMode: 'decimal' as const,
  enterKeyHint: 'done' as const,
  autoComplete: 'off',
  autoCorrect: 'off' as const,
  autoCapitalize: 'off' as const,
  spellCheck: false,
  onFocus: selectOnFocus,
};

/** 普通文本输入（密码等）：不用 type=password，避免部分机型安全键盘在弹窗里无法正常唤起。 */
const textInputProps = {
  inputMode: 'text' as const,
  enterKeyHint: 'done' as const,
  autoComplete: 'off',
  autoCorrect: 'off' as const,
  autoCapitalize: 'off' as const,
  spellCheck: false,
  onFocus: scrollFocusedIntoView,
};

/** 弹窗贴合「键盘上方」的可见区域：WebView 弹键盘时 layout viewport 不变、只有 visualViewport 缩小，
 *  所以把 visualViewport 的 offsetTop/height 写到根节点 CSS 变量，弹窗用它们定位、限高，避免底部按钮被键盘挡住。 */
function useFitVisualViewport() {
  useEffect(() => {
    const viewport = window.visualViewport;
    if (!viewport) return;
    const root = document.documentElement;
    const apply = () => {
      root.style.setProperty('--app-vvtop', `${viewport.offsetTop}px`);
      root.style.setProperty('--app-vvh', `${viewport.height}px`);
    };
    apply();
    viewport.addEventListener('resize', apply);
    viewport.addEventListener('scroll', apply);
    return () => {
      viewport.removeEventListener('resize', apply);
      viewport.removeEventListener('scroll', apply);
      root.style.removeProperty('--app-vvtop');
      root.style.removeProperty('--app-vvh');
    };
  }, []);
}

export default function BatchDialog({ mode, devices, onClose }: BatchDialogProps) {
  const native = hasNative();
  const meta = META[mode];
  useFitVisualViewport();
  const ordered = useMemo(() => [...devices].sort((a, b) => ipValue(a.ip) - ipValue(b.ip)), [devices]);
  const hikDevices = useMemo(() => ordered.filter((item) => item.brand === 'hikvision'), [ordered]);

  const firstPrefix = ordered[0] ? ipPrefix(ordered[0].ip) : '192.168.1';
  const [pass, setPass] = useState('');
  const [confirmPass, setConfirmPass] = useState('');
  const [oldPass, setOldPass] = useState('');
  const [newPass, setNewPass] = useState('');
  const [confirmNewPass, setConfirmNewPass] = useState('');
  const [startIp, setStartIp] = useState(() => suggestStartIp(devices));
  const [mask, setMask] = useState('255.255.255.0');
  const [gateway, setGateway] = useState(`${firstPrefix}.1`);
  const [error, setError] = useState('');
  const [phase, setPhase] = useState<'form' | 'running' | 'done'>('form');
  const [rows, setRows] = useState<Record<string, RowInfo>>({});
  const [progress, setProgress] = useState({ done: 0, total: 0 });
  const [summary, setSummary] = useState('');

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      if (event.kind !== 'batch' || !event.batch) return;
      const batch = event.batch;
      if (batch.action !== mode) return;
      if (batch.state === 'done') {
        setPhase('done');
        setSummary(batch.message);
        setProgress({ done: batch.done, total: batch.total });
        return;
      }
      setProgress({ done: batch.done, total: batch.total });
      setRows((prev) => ({
        ...prev,
        [batch.ip]: {
          state: batch.state === 'running' ? 'running' : batch.state === 'ok' ? 'ok' : 'fail',
          message: batch.message || prev[batch.ip]?.message || '',
        },
      }));
    });
  }, [mode, native]);

  // 批量改 IP 的顺延预览：只给海康设备分配地址，且从起始 IP 的最后一段依次 +1
  const assignment = useMemo(() => {
    const map = new Map<string, string>();
    if (mode !== 'ip') return map;
    const value = startIp.trim();
    if (!isValidIPv4(value)) return map;
    const base = ipPrefix(value);
    const lastOctet = Number(value.split('.')[3]);
    hikDevices.forEach((device, index) => {
      const octet = lastOctet + index;
      map.set(device.id, octet <= 254 ? `${base}.${octet}` : '');
    });
    return map;
  }, [mode, startIp, hikDevices]);

  const knownPasswords = (): string[] => {
    const set = new Set<string>();
    listCreds().forEach((item) => {
      if (item.pass) set.add(item.pass);
    });
    DEFAULT_CREDS.forEach((item) => {
      if (item.pass) set.add(item.pass);
    });
    ordered.forEach((device) => {
      const isapi = getIsapiAuth(device.ip);
      if (isapi?.pass) set.add(isapi.pass);
      const last = getLastAuth(device.ip);
      if (last?.pass) set.add(last.pass);
    });
    return Array.from(set);
  };

  const start = () => {
    setError('');
    if (!native) {
      setError('批量操作需要在 App 内使用');
      return;
    }
    if (hikDevices.length === 0) {
      setError('所选设备中没有海康设备，当前仅海康支持 ISAPI 批量操作');
      return;
    }
    const params: Record<string, unknown> = { others: knownPasswords() };
    if (mode === 'activate') {
      const issue = passwordIssue(pass, '激活密码');
      if (issue) return setError(issue);
      if (pass !== confirmPass) return setError('两次输入的激活密码不一致');
      params.password = pass;
    }
    if (mode === 'password') {
      const issue = passwordIssue(newPass, '新密码');
      if (issue) return setError(issue);
      if (newPass !== confirmNewPass) return setError('两次输入的新密码不一致');
      params.newPass = newPass;
      params.oldPass = oldPass;
    }
    if (mode === 'ip') {
      if (!isValidIPv4(startIp.trim())) return setError('起始 IP 格式不正确，例如 192.168.1.65');
      if (!isValidIPv4(mask.trim())) return setError('子网掩码格式不正确');
      if (!isValidIPv4(gateway.trim())) return setError('网关格式不正确');
      const lastOctet = Number(startIp.trim().split('.')[3]);
      if (lastOctet + hikDevices.length - 1 > 254) return setError('起始 IP 顺延后超出 254，请减小起始地址或分批操作');
      if (ordered.some((device) => device.ip === startIp.trim())) {
        return setError('起始 IP 与所选设备当前 IP 相同，请换一个起始地址');
      }
      const phoneIp = nativeWifiInfo()?.ip;
      if (phoneIp && startIp.trim() === phoneIp) return setError('起始 IP 与手机自身 IP 相同，请换一个起始地址');
      params.startIp = startIp.trim();
      params.mask = mask.trim();
      params.gateway = gateway.trim();
      params.oldPass = oldPass;
    }

    // 收起键盘，方便看进度
    const active = document.activeElement;
    if (active instanceof HTMLElement) active.blur();

    const initial: Record<string, RowInfo> = {};
    ordered.forEach((device) => {
      initial[device.ip] = { state: 'waiting', message: '' };
    });
    setRows(initial);
    setProgress({ done: 0, total: ordered.length });
    setPhase('running');
    nativeBatch(
      mode,
      ordered.map((device) => ({ ip: device.ip, brand: device.brand })),
      params,
    );
  };

  const okCount = Object.values(rows).filter((row) => row.state === 'ok').length;
  const failCount = Object.values(rows).filter((row) => row.state === 'fail').length;
  const nonHik = ordered.length - hikDevices.length;

  return (
    <Dialog
      open
      onOpenChange={(next) => {
        if (!next && phase !== 'running') onClose();
      }}
    >
      <DialogContent
        className="top-[calc(var(--app-vvtop,0px)_+_var(--app-vvh,100vh)/2)] flex max-h-[calc(var(--app-vvh,88vh)*0.92)] flex-col gap-0 overflow-hidden p-0 sm:max-w-[30rem]"
        onOpenAutoFocus={(event) => event.preventDefault()}
      >
        <DialogHeader className="shrink-0 px-4 pb-2 pt-4 pr-12 sm:px-5">
          <DialogTitle className="flex items-center gap-2 text-base">
            {mode === 'activate' ? (
              <ShieldCheck className="size-4 text-primary" />
            ) : mode === 'ip' ? (
              <Network className="size-4 text-primary" />
            ) : (
              <KeyRound className="size-4 text-primary" />
            )}
            {meta.title}
            <span className="rounded-sm border border-border px-1.5 py-0.5 font-mono text-[10px] font-normal text-muted-foreground">
              {ordered.length} 台
            </span>
          </DialogTitle>
          <DialogDescription className="text-[11px] leading-relaxed">{meta.desc}</DialogDescription>
        </DialogHeader>

        <div className="min-h-0 flex-1 space-y-2.5 overflow-y-auto px-4 pb-3 sm:px-5">
          {phase === 'form' && (
            <>
              {nonHik > 0 && (
                <div className="flex items-start gap-1.5 rounded-sm border border-warning/30 bg-warning/[0.06] px-2.5 py-1.5 text-[10px] leading-relaxed text-warning">
                  <TriangleAlert className="mt-0.5 size-3 shrink-0" />
                  <span>所选设备中有 {nonHik} 台非海康设备（TP-LINK / 水星等），会跳过并标记失败。</span>
                </div>
              )}

              {mode === 'activate' && (
                <>
                  <div>
                    <label className={labelClass}>激活密码（统一设置，8–16 位）</label>
                    <Input
                      value={pass}
                      onChange={(event) => setPass(event.target.value)}
                      className={inputClass}
                      placeholder="例如 qwert147258"
                      {...textInputProps}
                    />
                  </div>
                  <div>
                    <label className={labelClass}>确认激活密码</label>
                    <Input
                      value={confirmPass}
                      onChange={(event) => setConfirmPass(event.target.value)}
                      className={inputClass}
                      placeholder="再输入一次"
                      {...textInputProps}
                    />
                  </div>
                  <p className="text-[10px] leading-relaxed text-muted-foreground">
                    密码写入设备管理员 <span className="font-mono text-foreground">admin</span>；已激活的设备会跳过并提示。
                  </p>
                </>
              )}

              {mode === 'ip' && (
                <>
                  <div>
                    <label className={labelClass}>起始 IP</label>
                    <Input
                      value={startIp}
                      onChange={(event) => setStartIp(event.target.value)}
                      className={inputClass}
                      placeholder="192.168.1.65"
                      {...ipInputProps}
                    />
                  </div>
                  <div className="grid grid-cols-2 gap-2.5">
                    <div className="min-w-0">
                      <label className={labelClass}>子网掩码</label>
                      <Input
                        value={mask}
                        onChange={(event) => setMask(event.target.value)}
                        className={inputClass}
                        placeholder="255.255.255.0"
                        {...ipInputProps}
                      />
                    </div>
                    <div className="min-w-0">
                      <label className={labelClass}>默认网关</label>
                      <Input
                        value={gateway}
                        onChange={(event) => setGateway(event.target.value)}
                        className={inputClass}
                        placeholder="192.168.1.1"
                        {...ipInputProps}
                      />
                    </div>
                  </div>
                  <div>
                    <label className={labelClass}>当前管理员密码（可选）</label>
                    <Input
                      value={oldPass}
                      onChange={(event) => setOldPass(event.target.value)}
                      className={inputClass}
                      placeholder="留空则优先用本机已保存的密码"
                      {...textInputProps}
                    />
                  </div>
                </>
              )}

              {mode === 'password' && (
                <>
                  <div>
                    <label className={labelClass}>当前管理员密码（可选）</label>
                    <Input
                      value={oldPass}
                      onChange={(event) => setOldPass(event.target.value)}
                      className={inputClass}
                      placeholder="留空则优先用本机已保存的密码"
                      {...textInputProps}
                    />
                  </div>
                  <div>
                    <label className={labelClass}>新密码（统一设置，8–16 位）</label>
                    <Input
                      value={newPass}
                      onChange={(event) => setNewPass(event.target.value)}
                      className={inputClass}
                      placeholder="例如 Hik@2026new"
                      {...textInputProps}
                    />
                  </div>
                  <div>
                    <label className={labelClass}>确认新密码</label>
                    <Input
                      value={confirmNewPass}
                      onChange={(event) => setConfirmNewPass(event.target.value)}
                      className={inputClass}
                      placeholder="再输入一次"
                      {...textInputProps}
                    />
                  </div>
                </>
              )}

              {error && (
                <div className="flex items-start gap-1.5 rounded-sm border border-destructive/40 bg-destructive/10 px-2.5 py-1.5">
                  <TriangleAlert className="mt-0.5 size-3 shrink-0 text-destructive" />
                  <p className="text-[11px] leading-relaxed text-destructive">{error}</p>
                </div>
              )}
            </>
          )}

          {phase !== 'form' && (
            <div
              className={cn(
                'flex items-start gap-1.5 rounded-sm border px-2.5 py-1.5 text-[11px] leading-relaxed',
                failCount > 0
                  ? 'border-warning/40 bg-warning/[0.06] text-warning'
                  : 'border-success/40 bg-success/10 text-success',
              )}
            >
              {failCount > 0 ? (
                <TriangleAlert className="mt-0.5 size-3 shrink-0" />
              ) : (
                <CheckCircle2 className="mt-0.5 size-3 shrink-0" />
              )}
              <span>
                {phase === 'running'
                  ? `正在执行 ${progress.done}/${progress.total}…`
                  : `${summary || `完成：${okCount} 台成功，${failCount} 台失败`}${mode === 'ip' && okCount > 0 ? '。设备 IP 已变化，建议重新扫描更新列表' : ''}`}
              </span>
            </div>
          )}

          <div>
            <div className="mb-1 flex items-center justify-between">
              <span className={labelClass}>设备列表</span>
              {mode === 'ip' && phase === 'form' && (
                <span className="font-mono text-[10px] text-muted-foreground">海康设备按顺序顺延分配</span>
              )}
            </div>
            <div className="space-y-0.5 rounded-md border border-border bg-card/40 p-1.5">
              {ordered.map((device) => {
                const row = rows[device.ip] ?? { state: 'waiting' as RowState, message: '' };
                const isHik = device.brand === 'hikvision';
                const target = assignment.get(device.id);
                return (
                  <div key={device.id} className="flex items-start gap-2 rounded-sm px-1 py-1">
                    {phase === 'form' || row.state === 'waiting' ? (
                      <CircleDashed className="mt-0.5 size-3 shrink-0 text-muted-foreground" />
                    ) : row.state === 'running' ? (
                      <Loader2 className="mt-0.5 size-3 shrink-0 animate-spin text-primary" />
                    ) : row.state === 'ok' ? (
                      <CheckCircle2 className="mt-0.5 size-3 shrink-0 text-success" />
                    ) : (
                      <XCircle className="mt-0.5 size-3 shrink-0 text-destructive" />
                    )}
                    <div className="min-w-0 flex-1">
                      <div className="flex flex-wrap items-baseline gap-x-2">
                      <span className="font-mono text-xs text-foreground">{device.ip}</span>
                      {!device.activated && (
                        <span className="shrink-0 rounded-sm border border-warning/50 bg-warning/10 px-1 py-0.5 font-mono text-[9px] leading-none text-warning">
                          未激活
                        </span>
                      )}
                      <span className="min-w-0 truncate text-[10px] text-muted-foreground">{device.model}</span>
                      </div>
                      {phase === 'form' ? (
                        !isHik ? (
                          <p className="text-[10px] text-warning">非海康设备，跳过</p>
                        ) : mode === 'ip' ? (
                          <p className="font-mono text-[10px] text-primary">
                            → {target ? target : '超出 254 或起始 IP 无效'}
                          </p>
                        ) : null
                      ) : (
                        row.message && (
                          <p
                            className={cn(
                              'break-all text-[10px] leading-relaxed',
                              row.state === 'fail' ? 'text-destructive' : 'text-muted-foreground',
                            )}
                          >
                            {row.message}
                          </p>
                        )
                      )}
                    </div>
                  </div>
                );
              })}
            </div>
          </div>
        </div>

        <DialogFooter className="shrink-0 flex-row items-center gap-2 border-t border-border px-4 py-2.5 sm:justify-end sm:px-5">
          {phase !== 'running' && (
            <Button
              type="button"
              variant="outline"
              className="flex-1 sm:flex-none"
              onClick={onClose}
            >
              {phase === 'done' ? '关闭' : '取消'}
            </Button>
          )}
          {phase === 'form' && (
            <Button type="button" className="flex-1 sm:flex-none" onClick={start}>
              {meta.startLabel}
            </Button>
          )}
          {phase === 'running' && (
            <Button type="button" className="flex-1 sm:flex-none" disabled>
              <Loader2 className="size-4 animate-spin" />
              执行中…
            </Button>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
