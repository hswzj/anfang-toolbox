import { useCallback, useEffect, useRef, useState } from 'react';
import { Info, Pause, Play, RefreshCw, Signal, Wifi } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { toast } from 'sonner';
import { hasNative, nativeWifiLive, nativeWifiScan, type IWifiAp, type IWifiInfo } from '@/lib/native';
import { cn } from '@/lib/utils';

/** 每秒轮询一次；系统扫描另有 30 秒节流，两者配合才像“实时” */
const TICK_MS = 1000;
const SCAN_NUDGE_MS = 30_000;
const HISTORY_MAX = 40;

function clampPercent(rssi: number) {
  return Math.max(0, Math.min(100, Math.round((rssi + 100) * 2)));
}

/** dBm → 质量等级（信号强度经验区间） */
function quality(rssi: number) {
  if (rssi >= -50) return { label: '极佳', tone: 'success' as const, note: '满格，能跑满高码率' };
  if (rssi >= -60) return { label: '良好', tone: 'success' as const, note: '1080P 稳定' };
  if (rssi >= -70) return { label: '一般', tone: 'warning' as const, note: '可能掉帧，建议靠近' };
  if (rssi >= -80) return { label: '较弱', tone: 'warning' as const, note: '4K / 高码率会卡' };
  return { label: '极差', tone: 'danger' as const, note: '随时断连' };
}

const TONE_TEXT = {
  success: 'text-success',
  warning: 'text-warning',
  danger: 'text-destructive',
};

const TONE_BAR = {
  success: 'bg-success',
  warning: 'bg-warning',
  danger: 'bg-destructive',
};

const TONE_STROKE = {
  success: 'var(--success, #34d399)',
  warning: 'var(--warning, #fbbf24)',
  danger: 'var(--destructive, #f87171)',
};

function securityOf(capabilities: string) {
  if (!capabilities) return '—';
  if (capabilities.includes('WPA3')) return 'WPA3';
  if (capabilities.includes('WPA2')) return 'WPA2';
  if (capabilities.includes('WPA')) return 'WPA';
  if (capabilities.includes('WEP')) return 'WEP';
  return '开放';
}

function Bars({ rssi }: { rssi: number }) {
  const level = rssi >= -55 ? 4 : rssi >= -67 ? 3 : rssi >= -78 ? 2 : 1;
  return (
    <span className="inline-flex items-end gap-0.5">
      {[1, 2, 3, 4].map((item) => (
        <span
          key={item}
          className={cn('w-1 rounded-sm', item <= level ? 'bg-primary' : 'bg-border')}
          style={{ height: `${4 + item * 3}px` }}
        />
      ))}
    </span>
  );
}

function clockText(ms: number) {
  if (!ms) return '—';
  const d = new Date(ms);
  const p = (v: number) => String(v).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/** 连接信号的历史曲线：把最近 40 个采样画成折线，抖动看得见 */
function Trend({ samples, tone }: { samples: number[]; tone: keyof typeof TONE_STROKE }) {
  if (samples.length < 2) {
    return <div className="h-10 rounded-sm border border-dashed border-border" />;
  }
  const width = 300;
  const height = 40;
  const lo = -95;
  const hi = -25;
  const points = samples
    .map((rssi, index) => {
      const x = (index / (samples.length - 1)) * width;
      const y = height - ((Math.max(lo, Math.min(hi, rssi)) - lo) / (hi - lo)) * height;
      return `${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(' ');
  return (
    <svg viewBox={`0 0 ${width} ${height}`} className="h-10 w-full" preserveAspectRatio="none">
      <polyline points={points} fill="none" stroke={TONE_STROKE[tone]} strokeWidth="1.5" strokeLinejoin="round" />
    </svg>
  );
}

export default function WifiTool() {
  const native = hasNative();
  const [info, setInfo] = useState<IWifiInfo | null>(null);
  const [aps, setAps] = useState<IWifiAp[]>([]);
  const [live, setLive] = useState(true);
  const [updatedAt, setUpdatedAt] = useState(0);
  const [history, setHistory] = useState<number[]>([]);
  const trackKey = useRef('');
  const scanAt = useRef(0);

  const pull = useCallback(() => {
    if (!native) return;
    const snapshot = nativeWifiLive();
    setInfo(snapshot.info);
    setAps(snapshot.aps);
    setUpdatedAt(Date.now());
    const rssi = snapshot.info?.connected ? snapshot.info.rssi : null;
    const key = `${snapshot.info?.bssid ?? ''}|${snapshot.info?.ssid ?? ''}`;
    if (key !== trackKey.current) {
      trackKey.current = key;
      setHistory(rssi === null ? [] : [rssi]);
      return;
    }
    if (rssi === null) return;
    setHistory((prev) => [...prev.slice(-(HISTORY_MAX - 1)), rssi]);
  }, [native]);

  /** 首次进入立刻取一次，之后按开关节拍刷新 */
  useEffect(() => {
    if (!native) return;
    const first = window.setTimeout(pull, 0);
    return () => window.clearTimeout(first);
  }, [native, pull]);

  useEffect(() => {
    if (!native || !live) return;
    const timer = window.setInterval(pull, TICK_MS);
    return () => window.clearInterval(timer);
  }, [native, live, pull]);

  /** 周期性轻推一次系统扫描，缓存结果才会真的换新 */
  useEffect(() => {
    if (!native || !live) return;
    const nudge = () => {
      if (Date.now() - scanAt.current < SCAN_NUDGE_MS) return;
      scanAt.current = Date.now();
      nativeWifiScan();
    };
    const first = window.setTimeout(nudge, 400);
    const timer = window.setInterval(nudge, SCAN_NUDGE_MS);
    return () => {
      window.clearTimeout(first);
      window.clearInterval(timer);
    };
  }, [native, live]);

  const rescanNow = () => {
    if (!native) {
      toast.error('浏览器里读不到 WiFi 信息，请在 App 内打开');
      return;
    }
    nativeWifiScan();
    scanAt.current = Date.now();
    toast.info('已请求系统重新扫描，1～2 秒后列表刷新');
    window.setTimeout(pull, 1800);
  };

  const current = info?.connected ? info : null;
  const rssi = current?.rssi ?? -100;
  const percent = clampPercent(rssi);
  const grade = quality(rssi);
  const connectedAp = aps.find((item) => current?.bssid && item.bssid === current.bssid);
  const historyStats = history.length
    ? {
        last: history[history.length - 1],
        min: Math.min(...history),
        max: Math.max(...history),
        avg: Math.round(history.reduce((sum, item) => sum + item, 0) / history.length),
      }
    : null;

  if (!native) {
    return (
      <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] leading-relaxed text-muted-foreground">
        浏览器环境读不到手机 WiFi，请在 App 内打开本页查看真实信号强度。
      </p>
    );
  }

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="flex items-center gap-2 font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
          <span className={cn('size-1.5 rounded-full', live ? 'animate-pulse bg-success' : 'bg-border')} />
          {live ? '实时扫描中 · 每秒刷新' : '已暂停'}
          <span className="min-w-0 text-right tracking-normal">· {clockText(updatedAt)}</span>
        </span>
        <div className="flex gap-2">
          <Button
            type="button"
            variant={live ? 'outline' : 'default'}
            size="sm"
            className={live ? 'tool-btn h-8' : 'h-8'}
            onClick={() => setLive((value) => !value)}
          >
            {live ? <Pause className="size-3.5" /> : <Play className="size-3.5" />}
            {live ? '暂停' : '继续'}
          </Button>
          <Button type="button" variant="outline" size="sm" className="tool-btn h-8" onClick={pull}>
            <RefreshCw className="size-3.5" />
            立即刷新
          </Button>
          <Button type="button" size="sm" className="h-8" onClick={rescanNow}>
            <Signal className="size-3.5" />
            强制扫描
          </Button>
        </div>
      </div>

      {!info ? (
        <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] text-muted-foreground">
          读不到 WiFi 状态，确认系统 WiFi 已打开。
        </p>
      ) : info.error ? (
        <p className="rounded-sm border border-warning/40 bg-warning/10 px-3 py-3 text-[11px] text-warning">
          读取 WiFi 状态失败（{info.error}），这台机型可能限制了相关接口。
        </p>
      ) : !info.enabled ? (
        <p className="rounded-sm border border-warning/40 bg-warning/10 px-3 py-3 text-[11px] text-warning">
          手机 WiFi 当前是关闭状态，打开后再回来。
        </p>
      ) : !current ? (
        <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] text-muted-foreground">
          没有读到已连接的 WiFi（正在用移动数据，或没给「位置信息」权限——Android 拿不到 SSID 时会这样显示）。
        </p>
      ) : (
        <div className="rounded-md border border-border bg-card/40 p-4">
          <div className="flex items-start justify-between gap-3">
            <div className="min-w-0">
              <div className="flex items-center gap-2">
                <Wifi className="size-4 shrink-0 text-primary" />
                <span className="truncate text-[15px] text-foreground">{current.ssid || '（隐藏 SSID）'}</span>
              </div>
              <div className="mt-1 font-mono text-[10px] text-muted-foreground">
                {current.bssid} · {current.band || '—'} 信道 {current.channel || '—'} ·{' '}
                {securityOf(connectedAp?.capabilities ?? '')}
              </div>
            </div>
            <div className="shrink-0 text-right">
              <div className={cn('font-mono text-2xl tabular-nums', TONE_TEXT[grade.tone])}>{current.rssi} dBm</div>
              <div className={cn('text-[11px]', TONE_TEXT[grade.tone])}>{grade.label}</div>
              <div className="mt-1 font-mono text-[10px] text-muted-foreground">
                {current.linkSpeed ? `连接速率 ${current.linkSpeed} Mbps` : '连接速率 —'}
              </div>
            </div>
          </div>

          <div className="mt-3 h-2 w-full overflow-hidden rounded-full bg-border">
            <div
              className={cn('h-full rounded-full transition-all duration-500', TONE_BAR[grade.tone])}
              style={{ width: `${percent}%` }}
            />
          </div>
          <div className="mt-1 flex justify-between font-mono text-[10px] text-muted-foreground">
            <span>信号质量 {percent}%</span>
            <span>{grade.note}</span>
          </div>

          <div className="mt-3 rounded-sm border border-border/60 bg-background/40 px-2 py-1.5">
            <div className="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5 font-mono text-[9px] tracking-[0.12em] text-muted-foreground">
              <span className="shrink-0 whitespace-nowrap">最近 {history.length} 个采样</span>
              {historyStats && (
                <span className="normal-case tracking-normal">
                  最低 {historyStats.min} / 平均 {historyStats.avg} / 最高 {historyStats.max} dBm
                </span>
              )}
            </div>
            <Trend samples={history} tone={grade.tone} />
          </div>

          <div className="mt-4 grid grid-cols-1 gap-x-4 gap-y-2 border-t border-border pt-3 text-[11px] sm:grid-cols-2">
            <Row label="频段" value={`${current.band || '—'} · ${current.frequency || 0} MHz`} />
            <Row label="信道" value={String(current.channel || '—')} />
            <Row label="连接速率" value={current.linkSpeed ? `${current.linkSpeed} Mbps` : '—'} />
            <Row label="协商上限" value={current.maxSpeed ? `${current.maxSpeed} Mbps` : '—'} />
            <Row label="协议" value={current.wifiStandard || '—'} />
            <div className="col-span-1 flex items-center justify-between gap-3 sm:col-span-2">
              <span className="shrink-0 whitespace-nowrap text-xs text-muted-foreground">本机 IP</span>
              <span className="min-w-0 truncate text-right font-mono text-xs text-foreground">
                {current.ip || '—'}
              </span>
            </div>
          </div>

          <p className="mt-3 flex items-start gap-1.5 text-[10px] leading-relaxed text-muted-foreground">
            <Info className="mt-0.5 size-3 shrink-0" />
            看画面卡不卡主要看 dBm：高于 −60 才有余量跑 4K 高码率；低于 −75 时手机通常会自动降到 2.4G 或低速率，
            摄像头预览就容易掉帧。走两步看曲线抖动，比看单次数值更准。
          </p>
        </div>
      )}

      <div>
        <div className="flex items-center justify-between">
          <span className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
            附近 WiFi · {aps.length} 个 {live && <span className="text-success">· 实时</span>}
          </span>
          <span className="font-mono text-[10px] text-muted-foreground">按信号强弱排列</span>
        </div>

        <div className="mt-2 space-y-1.5">
          {aps.length === 0 && (
            <p className="rounded-sm border border-dashed border-border px-3 py-3 text-[11px] text-muted-foreground">
              还没有扫描结果：点右上角「强制扫描」；如果一直为空，是系统限制——Android 要求授予「位置信息」权限
              （首次打开 App 时弹出的那次授权，被拒的话要在系统设置 → 应用 → 安防工具箱 → 权限里补上）。
            </p>
          )}
          {aps.map((ap) => {
            const apGrade = quality(ap.rssi);
            const isCurrent = current?.bssid && ap.bssid === current.bssid;
            return (
              <div
                key={`${ap.bssid}-${ap.ssid}`}
                className={cn(
                  'flex items-center gap-3 rounded-sm border px-3 py-2',
                  isCurrent ? 'border-primary/40 bg-primary/5' : 'border-border bg-card/30',
                )}
              >
                <Bars rssi={ap.rssi} />
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[12px] text-foreground">
                    {ap.ssid || '（隐藏 SSID）'}
                    {isCurrent && <span className="ml-1.5 font-mono text-[9px] text-primary">已连接</span>}
                  </div>
                  <div className="font-mono text-[9px] text-muted-foreground">
                    {ap.band} · CH{ap.channel} · {securityOf(ap.capabilities)}
                  </div>
                </div>
                <div className="shrink-0 text-right">
                  <div className={cn('font-mono text-[12px] tabular-nums', TONE_TEXT[apGrade.tone])}>{ap.rssi}</div>
                  <div className="font-mono text-[9px] text-muted-foreground">{clampPercent(ap.rssi)}%</div>
                </div>
              </div>
            );
          })}
        </div>
      </div>
    </div>
  );
}

function Row({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex items-center justify-between gap-3">
      <span className="shrink-0 whitespace-nowrap text-xs text-muted-foreground">{label}</span>
      <span className="min-w-0 truncate text-right font-mono text-xs text-foreground">{value}</span>
    </div>
  );
}
