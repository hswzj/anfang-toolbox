import { useEffect, useMemo, useRef, useState } from 'react';
import { Eraser, Play, Square } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import type { ConsoleTone, IConsoleLine } from '@/data/tools';
import { isValidIPv4, sleep } from '@/lib/net';
import { hasNative, nativePing, nativeStop, nativeSubnetPrefix, subscribeNative } from '@/lib/native';
import { cn } from '@/lib/utils';
import ConsoleLog from '@/pages/Tools/sections/ConsoleLog';
import PingChart from '@/pages/Tools/sections/PingChart';

interface PingToolProps {
  initialHost?: string;
}

const PRESET_COUNTS = ['10', '20', '30', '50'];
const DEFAULT_COUNT = 10;
const MAX_COUNT = 500;
const DEFAULT_PREFIX = '192.168.1';

function clampCount(raw: string) {
  const value = Number.parseInt(raw, 10);
  if (Number.isNaN(value)) return DEFAULT_COUNT;
  return Math.max(1, Math.min(MAX_COUNT, value));
}

export default function PingTool({ initialHost }: PingToolProps) {
  // 默认目标跟随手机当前联网网段（网关一般在该网段 .1），取不到时回退 192.168.1.x
  const [subnetPrefix] = useState(() => nativeSubnetPrefix() ?? DEFAULT_PREFIX);
  const [target, setTarget] = useState(
    initialHost && initialHost.length > 0 ? initialHost : `${subnetPrefix}.1`,
  );
  const [countMode, setCountMode] = useState(String(DEFAULT_COUNT));
  const [customCount, setCustomCount] = useState(String(DEFAULT_COUNT));
  const [samples, setSamples] = useState<Array<number | null>>([]);
  const [lines, setLines] = useState<IConsoleLine[]>([]);
  const [running, setRunning] = useState(false);
  const seqRef = useRef(0);
  const cancelRef = useRef(false);
  const countRef = useRef(DEFAULT_COUNT);
  const native = hasNative();

  const total = countMode === 'custom' ? clampCount(customCount) : Number(countMode);
  countRef.current = total;

  const stats = useMemo(() => {
    const values = samples.filter((value): value is number => value != null);
    const lost = samples.length - values.length;
    const min = values.length > 0 ? Math.min(...values) : 0;
    const max = values.length > 0 ? Math.max(...values) : 0;
    const avg = values.length > 0 ? values.reduce((sum, value) => sum + value, 0) / values.length : 0;
    return {
      sent: samples.length,
      received: values.length,
      lost,
      lossRate: samples.length > 0 ? Math.round((lost / samples.length) * 100) : 0,
      min,
      max,
      avg,
    };
  }, [samples]);

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      if (event.task !== 'ping') return;
      if (event.kind === 'line') {
        seqRef.current += 1;
        const line: IConsoleLine = { id: `n-${seqRef.current}`, text: event.text, tone: event.tone };
        setLines((prev) => [...prev, line]);

        const time = /(?:时间|time)[=≈]([\d.]+)\s*ms/.exec(event.text);
        if (time) {
          const ms = Math.round(Number(time[1]));
          setSamples((prev) => [...prev, ms]);
        } else if (/超时|无法访问|不可达|unreachable|100% packet loss/i.test(event.text)) {
          setSamples((prev) => [...prev, null]);
        }
      }
      if (event.kind === 'done') {
        setRunning(false);
      }
    });
  }, [native]);

  const push = (text: string, tone: ConsoleTone = 'plain') => {
    seqRef.current += 1;
    const line: IConsoleLine = { id: `p-${seqRef.current}`, text, tone };
    setLines((prev) => [...prev, line]);
  };

  const run = async () => {
    if (running) return;
    if (!isValidIPv4(target)) {
      setLines([{ id: `p-${seqRef.current + 1}`, text: '目标地址格式不正确，请检查 IP', tone: 'err' }]);
      return;
    }

    const packets = total;
    seqRef.current = 0;
    cancelRef.current = false;
    setLines([]);
    setSamples([]);
    setRunning(true);

    if (native) {
      nativePing(target, packets);
      return;
    }

    push(`正在 Ping ${target} 具有 32 字节的数据:`);
    const times: number[] = [];
    const demo: Array<number | null> = [];

    for (let i = 1; i <= packets; i += 1) {
      await sleep(600);
      if (cancelRef.current) break;
      if (i % 7 === 0) {
        demo.push(null);
        setSamples([...demo]);
        push('请求超时。', 'warn');
        continue;
      }
      const time = 1 + Math.floor(Math.random() * 9);
      times.push(time);
      demo.push(time);
      setSamples([...demo]);
      push(`来自 ${target} 的回复: 字节=32 时间=${time}ms TTL=64`, 'ok');
    }

    if (cancelRef.current) {
      push('^C 已中断', 'warn');
    } else if (times.length > 0) {
      const lost = packets - times.length;
      const min = Math.min(...times);
      const max = Math.max(...times);
      const avg = Math.round(times.reduce((a, b) => a + b, 0) / times.length);
      push('', 'dim');
      push(`${target} 的 Ping 统计信息:`, 'dim');
      push(
        `    数据包: 已发送 = ${packets}，已接收 = ${times.length}，丢失 = ${lost} (${Math.round((lost / packets) * 100)}% 丢失)`,
        'dim',
      );
      push('往返行程的估计时间(以毫秒为单位):', 'dim');
      push(`    最短 = ${min}ms，最长 = ${max}ms，平均 = ${avg}ms`, 'dim');
    }

    setRunning(false);
  };

  const stop = () => {
    cancelRef.current = true;
    if (native) nativeStop();
  };

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-3">
        <div className="w-full min-w-0 sm:min-w-[220px] sm:flex-1">
          <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
            目标地址
          </label>
          <Input
            value={target}
            spellCheck={false}
            onChange={(event) => setTarget(event.target.value)}
            className="h-9 bg-background font-mono text-xs"
            placeholder={`${subnetPrefix}.64`}
          />
        </div>
        <div className="flex w-full flex-col gap-2 sm:w-auto sm:flex-1">
          <div className="flex items-end gap-2">
            <div className="w-[148px] shrink-0">
              <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
                次数
              </label>
              <Select value={countMode} onValueChange={setCountMode}>
                <SelectTrigger className="h-9 w-full bg-background font-mono text-xs">
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {PRESET_COUNTS.map((preset) => (
                    <SelectItem key={preset} value={preset}>
                      {preset} 次{preset === String(DEFAULT_COUNT) ? '（默认）' : ''}
                    </SelectItem>
                  ))}
                  <SelectItem value="custom">自定义</SelectItem>
                </SelectContent>
              </Select>
            </div>
            {countMode === 'custom' && (
              <div className="w-[92px] shrink-0">
                <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
                  包数 1-500
                </label>
                <Input
                  value={customCount}
                  inputMode="numeric"
                  spellCheck={false}
                  onChange={(event) => setCustomCount(event.target.value.replace(/[^\d]/g, ''))}
                  onBlur={() => setCustomCount(String(clampCount(customCount)))}
                  className="h-9 w-full bg-background font-mono text-xs"
                  placeholder="10"
                />
              </div>
            )}
            <span className="pb-2 font-mono text-[10px] text-muted-foreground">
              {total} 包
            </span>
          </div>
          <div className="flex items-center gap-2">
            {running ? (
              <Button
                type="button"
                variant="outline"
                className="tool-btn h-9 min-w-0 flex-1"
                onClick={stop}
              >
                <Square className="size-3.5" />
                停止
              </Button>
            ) : (
              <Button type="button" className="h-9 min-w-0 flex-1" onClick={run}>
                <Play className="size-3.5" />
                开始 Ping
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              className="tool-btn h-9 shrink-0 px-2.5 text-xs text-muted-foreground"
              onClick={() => {
                setLines([]);
                setSamples([]);
              }}
              disabled={running}
              aria-label="清空输出"
            >
              <Eraser className="size-3.5" />
              清空
            </Button>
          </div>
        </div>
      </div>

      <PingChart samples={samples} total={total} running={running} />

      <div className="grid grid-cols-3 gap-2 sm:grid-cols-6">
        {[
          { label: '已发送', value: `${stats.sent}/${total}` },
          { label: '已接收', value: `${stats.received}` },
          {
            label: '丢包率',
            value: `${stats.lossRate}%`,
            danger: stats.lost > 0,
          },
          { label: '最小', value: stats.received > 0 ? `${stats.min} ms` : '—' },
          { label: '平均', value: stats.received > 0 ? `${Math.round(stats.avg)} ms` : '—' },
          { label: '最大', value: stats.received > 0 ? `${stats.max} ms` : '—' },
        ].map((item) => (
          <div key={item.label} className="rounded-md border border-border bg-card/40 px-2.5 py-1.5">
            <div className="font-mono text-[9px] uppercase tracking-[0.14em] text-muted-foreground">{item.label}</div>
            <div
              className={cn(
                'font-mono text-sm tabular-nums',
                item.danger ? 'text-rose-500' : 'text-foreground',
              )}
            >
              {item.value}
            </div>
          </div>
        ))}
      </div>

      <ConsoleLog lines={lines} placeholder="输入目标地址后点击「开始 Ping」，实时输出链路探测结果。" />
    </div>
  );
}