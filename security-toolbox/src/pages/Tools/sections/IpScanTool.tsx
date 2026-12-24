import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ChevronDown, ChevronUp, Copy, Loader2, Play, Radar, Square } from 'lucide-react';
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
  mac?: string;
  vendor?: string;
  brand?: string;
  confidence?: 'high' | 'medium' | 'low';
  source?: 'ARP' | 'SADP';
  hint?: string;
  randomized?: boolean;
}

const TOTAL = 254;

const DEMO_BUSY: Record<number, Omit<IHostEntry, 'busy' | 'kindLabel'> & { label: string }> = {
  1: {
    kind: 'router', label: '水星 MERCURY · 路由器 / 网关', ports: [80, 443],
    mac: '98:3B:8F:11:20:01', brand: '水星 MERCURY', vendor: 'SHENZHEN MERCURY COMMUNICATION TECHNOLOGIES CO.,LTD.',
    confidence: 'high', source: 'ARP', hint: 'OUI SHENZHEN MERCURY COMMUNICATION TECHNOLOGIES CO.,LTD. + 网关地址',
  },
  2: {
    kind: 'pc', label: '联想 Lenovo · 电脑 / 服务器', ports: [445, 3389],
    mac: 'D8:9E:F3:4A:7C:02', brand: '联想 Lenovo', vendor: 'Lenovo (Beijing) Limited',
    confidence: 'high', source: 'ARP', hint: 'OUI Lenovo (Beijing) Limited + 端口 445,3389',
  },
  10: {
    kind: 'camera', label: '海康威视 · 网络摄像机', ports: [80, 554, 8000],
    mac: '44:19:B6:3C:10:0A', brand: '海康威视', vendor: 'Hangzhou Hikvision Digital Technology Co.,Ltd.',
    confidence: 'high', source: 'SADP', hint: 'OUI Hangzhou Hikvision Digital Technology Co.,Ltd. + SADP 型号 DS-2CD3T46',
  },
  64: {
    kind: 'camera', label: '大华 · 网络摄像机', ports: [80, 554, 37777],
    mac: '3C:EF:F6:64:00:40', brand: '大华', vendor: 'Zhejiang Dahua Technology Co., Ltd.',
    confidence: 'high', source: 'ARP', hint: 'OUI Zhejiang Dahua Technology Co., Ltd. + 端口 80,554,37777',
  },
  65: {
    kind: 'camera', label: 'TP-LINK · 网络摄像机', ports: [80, 554],
    mac: '50:C7:BF:65:00:41', brand: 'TP-LINK', vendor: 'TP-LINK TECHNOLOGIES CO.,LTD.',
    confidence: 'high', source: 'ARP', hint: 'OUI TP-LINK TECHNOLOGIES CO.,LTD. + 端口 80,554',
  },
  88: {
    kind: 'nas', label: '群晖 Synology · NAS 存储', ports: [80, 445, 5000],
    mac: '90:09:D0:88:00:58', brand: '群晖 Synology', vendor: 'Synology Incorporated',
    confidence: 'medium', source: 'ARP', hint: 'OUI Synology Incorporated + 端口 80,445,5000',
  },
  110: {
    kind: 'printer', label: '惠普 HP · 打印机', ports: [80, 9100],
    mac: '3C:52:82:6E:11:0E', brand: '惠普 HP', vendor: 'HP Inc.',
    confidence: 'high', source: 'ARP', hint: 'OUI HP Inc. + 打印端口 80,9100',
  },
  120: {
    kind: 'nvr', label: '海康威视 · 硬盘录像机 / NVR', ports: [80, 8000, 37777],
    mac: '68:A0:3E:12:78:C8', brand: '海康威视', vendor: 'Hangzhou Hikvision Digital Technology Co.,Ltd.',
    confidence: 'high', source: 'SADP', hint: 'OUI Hangzhou Hikvision Digital Technology Co.,Ltd. + SADP 型号 DS-7608NXI',
  },
  145: {
    kind: 'phone', label: '随机 MAC 终端 · 手机 / 移动终端', ports: [],
    mac: '02:A5:37:8C:91:45', brand: '', vendor: '',
    confidence: 'low', source: 'ARP', hint: '随机/虚拟 MAC，厂商不可信', randomized: true,
  },
  180: {
    kind: 'switch', label: '新华三 H3C · 交换机', ports: [80, 443],
    mac: '38:AD:8E:01:80:B4', brand: '新华三 H3C', vendor: 'New H3C Technologies Co., Ltd.',
    confidence: 'medium', source: 'ARP', hint: 'OUI New H3C Technologies Co., Ltd. + 端口 80,443',
  },
};

function kindClass(kind: string) {
  if (kind === 'camera' || kind === 'nvr') return 'bg-primary/85 text-primary-foreground';
  if (kind === 'free') return 'border border-border/70 bg-transparent text-muted-foreground/80';
  if (kind === 'router' || kind === 'switch') return 'bg-chart-2/70 text-background';
  if (kind === 'printer' || kind === 'nas') return 'bg-chart-4/70 text-background';
  if (kind === 'pc') return 'bg-chart-3/75 text-background';
  if (kind === 'phone' || kind === 'access' || kind === 'iot') return 'bg-chart-5/60 text-background';
  return 'bg-muted-foreground/60 text-background';
}

function confidenceLabel(confidence?: string) {
  if (confidence === 'high') return { text: '高', cls: 'border-success/40 bg-success/10 text-success' };
  if (confidence === 'medium') return { text: '中', cls: 'border-chart-4/40 bg-chart-4/10 text-chart-4' };
  return { text: '低', cls: 'border-border bg-muted/40 text-muted-foreground' };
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
  const [expandedIp, setExpandedIp] = useState<string | null>(null);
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
            ...prev[ip],
            busy: Boolean(event.busy),
            ports: event.ports ?? [],
            kind: event.hostKind ?? (event.busy ? 'unknown' : 'free'),
            kindLabel: event.kindLabel ?? (event.busy ? '未知设备' : '空闲'),
            mac: event.mac || prev[ip]?.mac,
          },
        }));
        if (typeof event.done === 'number') setScanned(event.done);
        return;
      }
      if (event.kind === 'ipmac' && event.macs?.length) {
        setEntries((prev) => {
          const next = { ...prev };
          for (const item of event.macs) {
            next[item.ip] = {
              ...next[item.ip],
              busy: true,
              mac: item.mac,
              vendor: item.vendor,
              brand: item.brand,
              kind: item.kind,
              kindLabel: item.kindLabel,
              confidence: item.confidence,
              source: item.source,
              hint: item.hint,
              randomized: item.randomized,
            };
          }
          return next;
        });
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

  const macCount = useMemo(() => busyList.filter(([, value]) => Boolean(value.mac)).length, [busyList]);
  const scannedCount = Object.keys(entries).length;
  const busyCount = busyList.length;
  const freeCount = freeList.length;
  const progress = Math.round(((running ? Math.max(scanned, scannedCount) : scannedCount) / TOTAL) * 100);

  const reset = (nextPrefix: string) => {
    setPrefix(nextPrefix);
    setEntries({});
    setScanned(0);
    setStopped(false);
    setExpandedIp(null);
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
          ? {
              busy: true,
              ports: demo.ports,
              kind: demo.kind,
              kindLabel: demo.label,
              mac: demo.mac,
              vendor: demo.vendor,
              brand: demo.brand,
              confidence: demo.confidence,
              source: demo.source,
              hint: demo.hint,
              randomized: demo.randomized,
            }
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
        <div className="mt-1.5 flex items-center justify-between font-mono text-[10px] text-muted-foreground">
          <span>MAC 识别 {macCount} / {busyCount} 台在线设备</span>
          <span>离线 OUI 库 · ARP + SADP</span>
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
              <p className="text-xs text-muted-foreground">{running ? '正在扫描地址占用与 MAC 信息…' : '暂无占用记录'}</p>
            </div>
          ) : (
            <div className="divide-y divide-border rounded-md border border-border">
              {busyList.map(([ip, entry]) => {
                const conf = confidenceLabel(entry.confidence);
                const open = expandedIp === ip;
                return (
                  <div key={ip}>
                    <div className="flex items-center gap-2 px-3 py-2.5 sm:gap-3">
                      <span
                        className={cn(
                          'size-1.5 shrink-0 rounded-full',
                          entry.kind === 'camera' || entry.kind === 'nvr' ? 'bg-primary' : 'bg-muted-foreground',
                        )}
                      />
                      <div className="min-w-0 flex-1">
                        <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5">
                          <span className="font-mono text-xs text-foreground">{ip}</span>
                          <span className="min-w-0 truncate text-[11px] text-foreground/90">{entry.kindLabel}</span>
                        </div>
                        <div className="mt-0.5 flex flex-wrap items-center gap-x-2.5 gap-y-0.5 font-mono text-[10px] text-muted-foreground">
                          {entry.mac ? (
                            <span className="text-chart-2">{entry.mac}</span>
                          ) : (
                            <span className="italic opacity-70">MAC 未获取</span>
                          )}
                          {entry.ports.length > 0 && <span>{entry.ports.join(', ')}</span>}
                          {entry.source && <span>{entry.source}</span>}
                          {entry.confidence && (
                            <span className={cn('rounded-sm border px-1 py-px text-[9px]', conf.cls)}>
                              {conf.text}
                            </span>
                          )}
                        </div>
                      </div>
                      <button
                        type="button"
                        aria-label={open ? '收起识别依据' : '展开识别依据'}
                        className="shrink-0 p-1 text-muted-foreground active:text-foreground"
                        onClick={() => setExpandedIp(open ? null : ip)}
                      >
                        {open ? <ChevronUp className="size-3.5" /> : <ChevronDown className="size-3.5" />}
                      </button>
                      <button
                        type="button"
                        aria-label={`复制 ${ip}`}
                        className="shrink-0 text-muted-foreground active:text-foreground"
                        onClick={() => copy(ip, `${ip} 已复制`)}
                      >
                        <Copy className="size-3.5" />
                      </button>
                    </div>
                    {open && (
                      <div className="space-y-1 border-t border-border/60 bg-card/30 px-3 py-2 font-mono text-[10px] leading-relaxed text-muted-foreground">
                        <div>MAC 地址：{entry.mac || '未获取（防火墙或 ARP 缓存未命中）'}</div>
                        {entry.vendor && <div>OUI 厂商：{entry.vendor}</div>}
                        {entry.brand && <div>归一化品牌：{entry.brand}</div>}
                        <div>识别依据：{entry.hint || '仅根据开放端口推断'}</div>
                        {entry.mac && (
                          <button
                            type="button"
                            className="mt-1 rounded-sm border border-border px-2 py-1 text-foreground active:bg-accent"
                            onClick={() => copy(entry.mac!, `${entry.mac} 已复制`)}
                          >
                            复制 MAC
                          </button>
                        )}
                      </div>
                    )}
                  </div>
                );
              })}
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
                title={entry ? `${ip} · ${entry.kindLabel}${entry.mac ? ` · ${entry.mac}` : ''}` : ip}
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
            <span className="size-2 rounded-[2px] bg-chart-3/75" />
            电脑 / 服务器
          </span>
          <span className="flex items-center gap-1.5">
            <span className="size-2 rounded-[2px] bg-chart-5/60" />
            手机 / 门禁 / IoT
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
            正在并发探测端口 + ICMP，并读取内核 ARP 表与 SADP 回报识别 MAC 设备…
          </>
        ) : (
          '识别原理：MAC 来源为内核 ARP 表与海康 SADP 组播；离线 IEEE OUI 库（MA-L/M/M/S）确定厂商，再结合开放端口 / 网关地址推断设备类型。随机 MAC（本地管理位）不采信厂商；开启防火墙且不回 ARP/ICMP 的设备可能拿不到 MAC。'
        )}
      </p>
    </div>
  );
}
