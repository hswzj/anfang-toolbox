import { useState } from 'react';
import { Calculator, HardDrive } from 'lucide-react';
import { Input } from '@/components/ui/input';
import { cn } from '@/lib/utils';

/** 常见码率预设（Mbps），对应安防摄像机主码流的典型值 */
const BITRATE_PRESETS = [
  { label: '2M', value: 2, hint: '1080P 低码率 / D1' },
  { label: '4M', value: 4, hint: '1080P 常用' },
  { label: '6M', value: 6, hint: '400 万像素' },
  { label: '8M', value: 8, hint: '600 万 / 4K 低码率' },
  { label: '12M', value: 12, hint: '4K 主码流' },
];

const HOURS_PRESETS = [
  { label: '24 小时', value: 24 },
  { label: '12 小时', value: 12 },
  { label: '8 小时', value: 8 },
];

const DISK_SIZES = [1, 2, 3, 4, 6, 8, 10, 12, 16];

function toNumber(text: string, fallback: number) {
  const value = Number(text);
  return Number.isFinite(value) && value > 0 ? value : fallback;
}

/** 容量(GB) = 码率(Mbps) / 8 × 3600 × 每天小时 × 天数 × 通道数 / 1024 */
function capacityGb(mbps: number, channels: number, hours: number, days: number) {
  return ((mbps / 8) * 3600 * hours * days * channels) / 1024;
}

function daysFor(gb: number, mbps: number, channels: number, hours: number) {
  const perDay = ((mbps / 8) * 3600 * hours * channels) / 1024;
  return perDay > 0 ? gb / perDay : 0;
}

function pretty(value: number) {
  if (!Number.isFinite(value)) return '—';
  if (value >= 1024) return `${(value / 1024).toFixed(2)} TB`;
  return `${value.toFixed(1)} GB`;
}

export default function CapacityTool() {
  const [mode, setMode] = useState<'capacity' | 'days'>('capacity');
  const [mbps, setMbps] = useState('4');
  const [channels, setChannels] = useState('4');
  const [hours, setHours] = useState(24);
  const [days, setDays] = useState('30');
  const [diskTb, setDiskTb] = useState('4');

  const rate = toNumber(mbps, 4);
  const ch = Math.max(1, Math.round(toNumber(channels, 1)));
  const keepDays = toNumber(days, 30);
  const diskGb = toNumber(diskTb, 4) * 1024;

  const needGb = capacityGb(rate, ch, hours, keepDays);
  const canDays = daysFor(diskGb, rate, ch, hours);
  const perDayGb = capacityGb(rate, ch, hours, 1);

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center gap-2">
        {(
          [
            { key: 'capacity', label: '算需要多大硬盘', icon: <Calculator className="size-3.5" /> },
            { key: 'days', label: '算能录多少天', icon: <HardDrive className="size-3.5" /> },
          ] as const
        ).map((item) => (
          <button
            key={item.key}
            type="button"
            onClick={() => setMode(item.key)}
            className={cn(
              'flex items-center gap-1.5 rounded-sm border px-3 py-1.5 text-[12px] transition-colors',
              mode === item.key
                ? 'border-primary/60 bg-primary/10 text-primary'
                : 'border-border bg-secondary/40 text-muted-foreground active:bg-accent',
            )}
          >
            {item.icon}
            {item.label}
          </button>
        ))}
      </div>

      <div className="grid gap-4 sm:grid-cols-2">
        <div>
          <label className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
            单路码率 Mbps
          </label>
          <Input
            value={mbps}
            onChange={(event) => setMbps(event.target.value)}
            inputMode="decimal"
            className="mt-1.5 h-9 bg-background font-mono text-xs"
          />
          <div className="mt-2 flex flex-wrap gap-1.5">
            {BITRATE_PRESETS.map((preset) => (
              <button
                key={preset.label}
                type="button"
                title={preset.hint}
                onClick={() => setMbps(String(preset.value))}
                className={cn(
                  'rounded-sm border px-2 py-0.5 font-mono text-[10px]',
                  Number(mbps) === preset.value
                    ? 'border-primary/50 bg-primary/10 text-primary'
                    : 'border-border bg-secondary/40 text-muted-foreground',
                )}
              >
                {preset.label}
              </button>
            ))}
          </div>
        </div>

        <div>
          <label className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">通道数</label>
          <Input
            value={channels}
            onChange={(event) => setChannels(event.target.value)}
            inputMode="numeric"
            className="mt-1.5 h-9 bg-background font-mono text-xs"
          />
          <p className="mt-2 text-[10px] leading-relaxed text-muted-foreground">
            4 路 NVR 填 4，8 路填 8；只算单台摄像机填 1。
          </p>
        </div>

        <div>
          <label className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
            每天录像时长
          </label>
          <div className="mt-1.5 flex gap-1.5">
            {HOURS_PRESETS.map((preset) => (
              <button
                key={preset.value}
                type="button"
                onClick={() => setHours(preset.value)}
                className={cn(
                  'flex-1 rounded-sm border px-2 py-1.5 font-mono text-[11px]',
                  hours === preset.value
                    ? 'border-primary/50 bg-primary/10 text-primary'
                    : 'border-border bg-secondary/40 text-muted-foreground',
                )}
              >
                {preset.label}
              </button>
            ))}
          </div>
        </div>

        {mode === 'capacity' ? (
          <div>
            <label className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
              需要保留天数
            </label>
            <Input
              value={days}
              onChange={(event) => setDays(event.target.value)}
              inputMode="numeric"
              className="mt-1.5 h-9 bg-background font-mono text-xs"
            />
          </div>
        ) : (
          <div>
            <label className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
              单块硬盘容量 TB
            </label>
            <Input
              value={diskTb}
              onChange={(event) => setDiskTb(event.target.value)}
              inputMode="decimal"
              className="mt-1.5 h-9 bg-background font-mono text-xs"
            />
          </div>
        )}
      </div>

      <div className="rounded-md border border-primary/30 bg-primary/5 px-4 py-4">
        {mode === 'capacity' ? (
          <>
            <div className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">需要容量</div>
            <div className="mt-1 font-mono text-2xl text-primary">{pretty(needGb)}</div>
            <div className="mt-1.5 text-[11px] leading-relaxed text-muted-foreground">
              {ch} 路 × {rate} Mbps × {hours}h/天 × {keepDays} 天 · 单路每天约 {pretty(perDayGb)}
            </div>
          </>
        ) : (
          <>
            <div className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">可录时长</div>
            <div className="mt-1 font-mono text-2xl text-primary">{canDays.toFixed(1)} 天</div>
            <div className="mt-1.5 text-[11px] leading-relaxed text-muted-foreground">
              {diskTb} TB 实际按 {diskGb.toFixed(0)} GB 算 · {ch} 路 × {rate} Mbps × {hours}h/天 · 单路每天约{' '}
              {pretty(perDayGb)}
            </div>
          </>
        )}
      </div>

      <div>
        <div className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
          常用硬盘对照（{ch} 路 · {rate} Mbps · {hours}h/天）
        </div>
        <div className="mt-2 overflow-hidden rounded-sm border border-border">
          <table className="w-full text-[11px]">
            <thead className="bg-card/60 text-muted-foreground">
              <tr>
                <th className="px-3 py-1.5 text-left font-normal">硬盘</th>
                <th className="px-3 py-1.5 text-right font-normal">可录天数</th>
                <th className="px-3 py-1.5 text-right font-normal">单路可录</th>
              </tr>
            </thead>
            <tbody className="font-mono">
              {DISK_SIZES.map((size) => {
                const totalDays = daysFor(size * 1024, rate, ch, hours);
                const singleDays = daysFor(size * 1024, rate, 1, hours);
                return (
                  <tr key={size} className="border-t border-border">
                    <td className="px-3 py-1.5 text-foreground">{size} TB</td>
                    <td className="px-3 py-1.5 text-right text-foreground">{totalDays.toFixed(1)}</td>
                    <td className="px-3 py-1.5 text-right text-muted-foreground">{singleDays.toFixed(1)}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
        <p className="mt-2 text-[10px] leading-relaxed text-muted-foreground">
          按 24 小时连续录像、CBR 码率估算；实际 H.265 智能编码、移动侦测录像会更省，硬盘格式化后的可用容量也要按 0.93 折算。
        </p>
      </div>
    </div>
  );
}
