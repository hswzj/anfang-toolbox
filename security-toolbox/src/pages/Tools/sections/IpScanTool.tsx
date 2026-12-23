import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, Copy, Loader2, Play, Radar, Square } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { rangePrefix, sleep } from '@/lib/net';
import { hasNative, nativeIpScan, nativeStop, nativeSubnetPrefix, subscribeNative } from '@/lib/native';
import { cn } from '@/lib/utils';

interface IHostEntry {
  busy: boolean;
  ports: number[];
  kind: string;
  kindLabel: string;
}

const TOTAL = 254;

const DEMO_BUSY: Record<number, { kind: string; label: string; ports: number[] }> = {
  1: { kind: 'router', label: '路由器 / 网关', ports: [80, 443] },
  2: { kind: 'pc', label: '电脑 / 服务器', ports: [445] },
  10: { kind: 'camera', label: '网络摄像机', ports: [80, 554] },
  64: { kind: 'camera', label: '网络摄像机', ports: [80, 554, 8000] },
  65: { kind: 'camera', label: '网络摄像机', ports: [80, 554, 37777] },
  66: { kind: 'camera', label: '网络摄像机', ports: [80, 554] },
  88: { kind: 'nas', label: 'NAS 存储', ports: [80, 445] },
  101: { kind: 'camera', label: '网络摄像机', ports: [80, 554, 2020] },
  102: { kind: 'camera', label: '网络摄像机', ports: [554, 34567] },
  110: { kind: 'printer', label: '打印机', ports: [80, 9100] },
  120: { kind: 'camera', label: '网络摄像机', ports: [80, 8000] },
  180: { kind: 'camera', label: '网络摄像机', ports: [80, 554, 8899] },
  200: { kind: 'camera', label: '硬盘录像机', ports: [80, 8000, 37777] },
  254: { kind: 'router', label: '路由器 / 网关', ports: [443] },
};

function kindClass(kind: string) {
  if (kind === 'camera' || kind === 'nvr') return 'bg-primary/85 text-primary-foreground';
  if (kind === 'free') return 'border border-border/70 bg-transparent text-muted-foreground/80';
  if (kind === 'router' || kind === 'switch') return 'bg-chart-2/70 text-background';
  if (kind === 'printer' || kind === 'nas') return 'bg-chart-4/70 text-background';
  return 'bg-muted-foreground/60 text-background';
}

export default function IpScanTool() {
  // 默认扫描范围跟随手机当前联网网段，取不到时回退 192.168.1.x
  const [initialPrefix] = useState(() => nativeSubnetPrefix() ?? '192.168.1');
  const [range, setRange] = useState(`${initialPrefix}.1-254`);
  const [prefix, setPrefix] = useState(initialPrefix);
  const [entries, setEntries] = useState<Record<string, IHostEntry>>({});
  const [running, setRunning] = useState(false);
  const [scanned, setScanned] = useState(0);
  const [stopped, setStopped] = useState(false);
  const [expandFree, setExpandFree] = useState(false);
  const cancelledRef = useRef(false);
  const native = hasNative();

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      if (event.kind === 'ip' && event.ip) {
        const ip = event.ip;
        setEntries((prev) => ({
          ...prev,
          [ip]: {
            busy: Boolean(event.busy),
            ports: event.ports ?? [],
            kind: event.hostKind ?? (event.busy ? 'unknown' : 'free'),
            kindLabel: event.kindLabel ?? (event.busy ? '未知设备' : '空闲'),
          },
        }));
        if (typeof event.done === 'number') setScanned(event.done);
        return;
      }
      if (event.kind === 'done' && event.task === 'ipscan') {
        setRunning(false);
        setScanned(TOTAL);
      }
    });
  }, [native]);

  const busyList = useMemo(
    () =>
      Object.entries(entries)
        .filter(([, value]) => value.busy)
        .sort((a, b) => Number(a[0].split('.')[3]) - Number(b[0].split('.')[3])),
    [entries],
  );

  const freeList = useMemo(() => {
    const result: string[] = [];
    for (let i = 1; i <= TOTAL; i += 1) {
      const ip = `${prefix}.${i}`;
      const entry = entries[ip];
      if (entry && !entry.busy) result.push(ip);
    }
    return result;
  }, [entries, prefix]);

  const scannedCount = Object.keys(entries).length;
  const busyCount = busyList.length;
  const freeCount = freeList.length;
  const progress = Math.round(((running ? Math.max(scanned, scannedCount) : scannedCount) / TOTAL) * 100);

  const reset = (nextPrefix: string) => {
    setPrefix(nextPrefix);
    setEntries({});
    setScanned(0);
    setStopped(false);
    cancelledRef.current = false;
  };

  const run = async () => {
    if (running) return;
    const nextPrefix = rangePrefix(range);
    reset(nextPrefix);
    setRunning(true);

    if (native) {
      nativeIpScan(nextPrefix);
      return;
    }

    for (let i = 1; i <= TOTAL; i += 1) {
      if (cancelledRef.current) break;
      const ip = `${nextPrefix}.${i}`;
      const demo = DEMO_BUSY[i];
      setEntries((prev) => ({
        ...prev,
        [ip]: demo
          ? { busy: true, ports: demo.ports, kind: demo.kind, kindLabel: demo.label }
          : { busy: false, ports: [], kind: 'free', kindLabel: '空闲' },
      }));
      setScanned(i);
      if (i % 8 === 0) await sleep(40);
    }
    setRunning(false);
  };

  const stop = () => {
    cancelledRef.current = true;
    setStopped(true);
    if (native) nativeStop();
    setRunning(false);
  };

  const copy = async (text: string, tip: string) => {
    try {
      await navigator.clipboard.writeText(text);
      toast.success(tip);
    } catch {
      toast.error('当前环境不支持复制');
    }
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-end gap-3">
        <div className="w-full min-w-0 flex-1 sm:min-w-[240px]">
          <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
            扫描范围
          </label>
          <Input
            value={range}
            spellCheck={false}
            onChange={(event) => setRange(event.target.value)}
            className="h-9 bg-background font-mono text-xs"
            placeholder={`${initialPrefix}.1-254`}
          />
        </div>
        {running ? (
          <Button type="button" variant="outline" className="tool-btn h-9 w-full sm:w-auto" onClick={stop}>
            <Square className="size-3.5" />
            停止
          </Button>
        ) : (
          <Button type="button" className="h-9 w-full sm:w-auto" onClick={run}>
            <Play className="size-3.5" />
            开始扫描
          </Button>
        )}
      </div>

      <div className="grid grid-cols-3 gap-2">
        {[
          { label: '地址总数', value: TOTAL, tone: 'text-foreground' },
          { label: '已占用', value: busyCount, tone: 'text-primary' },
          { label: '空闲', value: freeCount, tone: 'text-success' },
        ].map((item) => (
          <div key={item.label} className="rounded-md border border-border bg-card/40 px-3 py-2.5">
            <div className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
              {item.label}
            </div>
            <div className={cn('mt-1 font-mono text-xl font-semibold tabular-nums', item.tone)}>{item.value}</div>
          </div>
        ))}
      </div>

      <div>
        <div className="flex items-center justify-between font-mono text-[11px] text-muted-foreground">
          <span>
            {running
              ? `扫描中 · 已完成 ${Math.max(scanned, scannedCount)} / ${TOTAL}`
              : stopped
                ? `扫描已停止 · 完成 ${scannedCount} / ${TOTAL}`
                : scannedCount > 0
                  ? `扫描完成 · ${TOTAL} 个地址已探测`
                  : '待机 · 点击开始扫描'}
          </span>
          <span className="tabular-nums">{progress}%</span>
        </div>
        <div className="mt-1.5 h-1.5 w-full overflow-hidden rounded-full bg-border">
          <div
            className={cn(
              'h-full rounded-full',
              running ? 'bg-primary' : 'bg-success',
            )}
            style={{ width: `${progress}%` }}
          />
        </div>
      </div>

      <Tabs defaultValue="busy">
        <TabsList className="w-full justify-start gap-1 overflow-x-auto bg-transparent p-0">
          <TabsTrigger value="busy" className="tool-tab shrink-0 px-3 text-xs">
            已占用 {busyCount}
          </TabsTrigger>
          <TabsTrigger value="free" className="tool-tab shrink-0 px-3 text-xs">
            空闲 {freeCount}
          </TabsTrigger>
        </TabsList>

        <TabsContent value="busy" className="mt-3">
          {busyList.length === 0 ? (
            <div className="flex flex-col items-center justify-center gap-2 rounded-md border border-border bg-card/30 px-6 py-8 text-center">
              <Radar className={cn('size-5 text-muted-foreground', running && 'animate-pulse text-primary')} />
              <p className="text-xs text-muted-foreground">{running ? '正在扫描地址占用情况…' : '暂无占用记录'}</p>
            </div>
          ) : (
            <div className="divide-y divide-border rounded-md border border-border">
              {busyList.map(([ip, entry]) => (
                <div key={ip} className="flex items-center gap-3 px-3 py-2.5">
                  <span
                    className={cn(
                      'size-1.5 shrink-0 rounded-full',
                      entry.kind === 'camera' || entry.kind === 'nvr' ? 'bg-primary' : 'bg-muted-foreground',
                    )}
                  />
                  <span className="font-mono text-xs text-foreground">{ip}</span>
                  <span className="min-w-0 flex-1 truncate text-[11px] text-muted-foreground">{entry.kindLabel}</span>
                  <span className="hidden shrink-0 font-mono text-[10px] text-muted-foreground sm:block">
                    {entry.ports.join(', ')}
                  </span>
                  <button
                    type="button"
                    className="shrink-0 text-muted-foreground active:text-foreground"
                    onClick={() => copy(ip, `${ip} 已复制`)}
                  >
                    <Copy className="size-3.5" />
                  </button>
                </div>
              ))}
            </div>
          )}
        </TabsContent>

        <TabsContent value="free" className="mt-3">
          {freeList.length === 0 ? (
            <div className="flex flex-col items-center justify-center gap-2 rounded-md border border-border bg-card/30 px-6 py-8 text-center">
              <Radar className={cn('size-5 text-muted-foreground', running && 'animate-pulse text-success')} />
              <p className="text-xs text-muted-foreground">
                {running ? '规划中的空闲地址会实时出现…' : '暂无空闲地址记录'}
              </p>
            </div>
          ) : (
            <div className="space-y-3 rounded-md border border-border p-3">
              <div className="flex items-center justify-between">
                <span className="font-mono text-[11px] text-muted-foreground">可用地址 {freeList.length} 个</span>
                <Button
                  type="button"
                  variant="outline"
                  size="sm"
                  className="tool-btn h-7 px-2 text-[11px]"
                  onClick={() => copy(freeList.join('\n'), `已复制 ${freeList.length} 个空闲地址`)}
                >
                  <Copy className="size-3" />
                  复制全部
                </Button>
              </div>
              <div className="flex flex-wrap gap-1.5">
                {(expandFree ? freeList : freeList.slice(0, 18)).map((ip) => (
                  <button
                    key={ip}
                    type="button"
                    onClick={() => copy(ip, `${ip} 已复制`)}
                    className="flex items-center gap-1 rounded-sm border border-success/30 bg-success/5 px-1.5 py-0.5 font-mono text-[10px] text-success active:bg-success/15"
                  >
                    <Check className="size-2.5" />
                    {ip}
                  </button>
                ))}
              </div>
              {freeList.length > 18 && (
                <button
                  type="button"
                  onClick={() => setExpandFree((prev) => !prev)}
                  className="w-full rounded-sm border border-border bg-secondary/40 py-1.5 font-mono text-[10px] text-muted-foreground active:bg-accent"
                >
                  {expandFree ? '收起' : `展开全部 ${freeList.length} 个空闲地址`}
                </button>
              )}
            </div>
          )}
        </TabsContent>
      </Tabs>

      <div className="rounded-md border border-border bg-card/30 p-3">
        <div className="mb-2 flex items-center justify-between font-mono text-[10px] text-muted-foreground">
          <span>地址占用视图 · {prefix}.1 - {prefix}.254</span>
          <span className="tabular-nums">{scannedCount}/254</span>
        </div>
        <div className="grid grid-cols-10 gap-1 sm:grid-cols-16">
          {Array.from({ length: TOTAL }, (_, index) => {
            const last = index + 1;
            const ip = `${prefix}.${last}`;
            const entry = entries[ip];
            const state = entry ? (entry.busy ? entry.kind : 'free') : 'pending';
            return (
              <div
                key={last}
                title={entry ? `${ip} · ${entry.kindLabel}` : ip}
                className={cn(
                  'grid h-6 place-items-center rounded-[3px] font-mono text-[9.5px] tabular-nums transition-colors',
                  state === 'pending' ? 'bg-border/55 text-background/70' : kindClass(state),
                )}
              >
                {last}
              </div>
            );
          })}
        </div>
        <div className="mt-3 flex flex-wrap items-center gap-x-4 gap-y-1.5 font-mono text-[10px] text-muted-foreground">
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] bg-primary/85" />
            摄像头 / NVR
          </span>
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] bg-chart-2/70" />
            路由器 / 交换机
          </span>
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] bg-chart-4/70" />
            打印机 / NAS
          </span>
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] bg-muted-foreground/60" />
            其他在线设备
          </span>
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] border border-border/70" />
            空闲
          </span>
        </div>
      </div>

      <p className="flex items-start gap-1.5 font-mono text-[10px] leading-relaxed text-muted-foreground">
        {running ? (
          <>
            <Loader2 className="mt-0.5 size-3 shrink-0 animate-spin" />
            正在并发探测常见端口并补发 ICMP，结果实时回填到上方网格。
          </>
        ) : (
          '判定方式：常见端口 TCP 探测 + ICMP 补探。开启防火墙且不响应 ICMP 的终端可能被误判为空闲。'
        )}
      </p>
    </div>
  );
}