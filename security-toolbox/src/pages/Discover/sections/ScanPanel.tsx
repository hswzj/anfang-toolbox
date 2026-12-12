import { Play, Radar, Square } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import { SCAN_PROTOCOLS } from '@/data/devices';
import { hasNative, nativeWifiInfo } from '@/lib/native';
import { cn } from '@/lib/utils';

interface ScanPanelProps {
  nic: string;
  onNicChange: (value: string) => void;
  range: string;
  onRangeChange: (value: string) => void;
  protocols: string[];
  onToggleProtocol: (key: string) => void;
  status: 'idle' | 'scanning' | 'done';
  progress: number;
  found: number;
  onStart: () => void;
  onCancel: () => void;
}

const scannedOf = (progress: number) => Math.round((progress / 100) * 254);

export default function ScanPanel({
  nic,
  onNicChange,
  range,
  onRangeChange,
  protocols,
  onToggleProtocol,
  status,
  progress,
  found,
  onStart,
  onCancel,
}: ScanPanelProps) {
  const scanning = status === 'scanning';
  // 网卡名与地址都取真机实际值，不再写死 eth0 / 192.168.1.24 这类占位
  const localIp = hasNative() ? nativeWifiInfo()?.ip ?? '' : '';

  return (
    <section className="border-b border-border bg-card/40 px-4 py-4 md:px-6 md:py-5">
      <div className="flex flex-col gap-5 xl:flex-row xl:items-stretch">
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-end gap-3">
            <div className="w-full sm:w-[184px]">
              <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
                网卡
              </label>
              <Select value={nic} onValueChange={onNicChange}>
                <SelectTrigger className="h-9 bg-background font-mono text-xs">
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="wlan0">{localIp ? `wlan0 · ${localIp}` : 'wlan0（当前网络）'}</SelectItem>
                  <SelectItem value="all">全部网卡</SelectItem>
                </SelectContent>
              </Select>
            </div>

            <div className="w-full min-w-0 flex-1 sm:min-w-[260px]">
              <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
                扫描范围
              </label>
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
                <Input
                  value={range}
                  onChange={(event) => onRangeChange(event.target.value)}
                  spellCheck={false}
                  className="h-9 min-w-0 flex-1 bg-background font-mono text-[11px]"
                  placeholder="192.168.1.1 - 192.168.1.254"
                />
                {scanning ? (
                  <Button type="button" variant="outline" className="h-9 w-full shrink-0 sm:w-auto" onClick={onCancel}>
                    <Square className="size-3.5" />
                    停止
                  </Button>
                ) : (
                  <Button type="button" className="h-9 w-full shrink-0 sm:w-auto" onClick={onStart}>
                    <Play className="size-3.5" />
                    开始扫描
                  </Button>
                )}
              </div>
            </div>
          </div>

          <div className="mt-4 flex flex-wrap items-center gap-2">
            <span className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">协议</span>
            {SCAN_PROTOCOLS.map((item) => {
              const active = protocols.includes(item.key);
              return (
                <button
                  key={item.key}
                  type="button"
                  title={item.hint}
                  onClick={() => onToggleProtocol(item.key)}
                  className={cn(
                    'rounded-sm border px-2.5 py-1 text-xs transition-colors',
                    active
                      ? 'border-primary/50 bg-primary/10 text-primary'
                      : 'border-border text-muted-foreground hover:border-border hover:text-foreground',
                  )}
                >
                  {item.label}
                </button>
              );
            })}
            <span className="ml-1 font-mono text-[11px] text-muted-foreground">
              {protocols.length === 0 ? '未启用协议，扫描将无结果' : `已启用 ${protocols.length} 种发现方式`}
            </span>
          </div>

          <div className="mt-4">
            <div className="flex items-center justify-between font-mono text-[11px] text-muted-foreground">
              <span>
                {scanning
                  ? `正在探测 · 已扫描 ${scannedOf(progress)} / 254 个地址`
                  : status === 'done'
                    ? '扫描完成 · 254 个地址已探测'
                    : '待机 · 点击开始扫描'}
              </span>
              <span className="tabular-nums">{progress}%</span>
            </div>
            <div className="mt-1.5 h-1 w-full overflow-hidden rounded-full bg-border">
              <div
                className={cn(
                  'h-full rounded-full transition-[width] duration-500 ease-out',
                  status === 'done' ? 'bg-success' : 'bg-primary',
                )}
                style={{ width: `${progress}%` }}
              />
            </div>
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-5 border-border xl:border-l xl:pl-6">
          <div>
            <div className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">发现设备</div>
            <div className="mt-1 flex items-baseline gap-1.5">
              <span className="font-mono text-4xl font-semibold leading-none tabular-nums text-foreground">
                {String(found).padStart(2, '0')}
              </span>
              <span className="text-xs text-muted-foreground">台</span>
            </div>
          </div>
          <div className="hidden w-px self-stretch bg-border sm:block" />
          <div className="hidden sm:block">
            <div className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">发现方式</div>
            <div className="mt-2 flex items-center gap-1.5 text-xs text-foreground">
              <Radar className={cn('size-3.5', scanning ? 'animate-pulse text-primary' : 'text-muted-foreground')} />
              {scanning ? 'ONVIF 组播监听中' : status === 'done' ? 'ONVIF / 私有协议' : '未启动'}
            </div>
            <div className="mt-1 font-mono text-[11px] text-muted-foreground">超时 1500ms · 重试 1 次</div>
          </div>
        </div>
      </div>
    </section>
  );
}