import { cn } from '@/lib/utils';

interface PingChartProps {
  /** 每个包的结果：毫秒数；null 表示该包超时丢失 */
  samples: Array<number | null>;
  /** 本次计划发送的包数，用来画出待测空位 */
  total: number;
  running: boolean;
}

/** 延迟越高颜色越暖，方便一眼扫出抖动大的包 */
function barTone(ms: number) {
  if (ms <= 20) return 'bg-emerald-500/85';
  if (ms <= 60) return 'bg-lime-500/85';
  if (ms <= 120) return 'bg-amber-500/85';
  if (ms <= 250) return 'bg-orange-500/85';
  return 'bg-rose-500/85';
}

export default function PingChart({ samples, total, running }: PingChartProps) {
  const values = samples.filter((value): value is number => value != null);
  const peak = values.length > 0 ? Math.max(...values) : 0;
  const scale = Math.max(10, Math.ceil((peak * 1.2) / 10) * 10);
  const lost = samples.length - values.length;
  const lossRate = samples.length > 0 ? Math.round((lost / samples.length) * 100) : 0;
  const avg = values.length > 0 ? values.reduce((sum, value) => sum + value, 0) / values.length : 0;
  const pending = Math.max(0, Math.min(total, 200) - samples.length);

  const heightOf = (ms: number | null) => {
    if (ms == null) return 100;
    return Math.max(2, Math.min(100, (ms / scale) * 100));
  };

  return (
    <div className="rounded-md border border-border bg-background/40 p-2.5">
      <div className="mb-2 flex items-center justify-between gap-2 font-mono text-[10px] text-muted-foreground">
        <span className="uppercase tracking-[0.16em]">延迟 · 丢包</span>
        <span className="flex items-center gap-2">
          {lost > 0 && <span className="text-rose-500">丢包 {lossRate}%</span>}
          <span>峰值 {peak} ms</span>
        </span>
      </div>

      <div className="relative h-[104px] w-full overflow-hidden rounded-sm bg-muted/20">
        <div className="pointer-events-none absolute inset-0 flex flex-col justify-between">
          <div className="border-t border-dashed border-border/50" />
          <div className="border-t border-dashed border-border/50" />
          <div className="border-t border-dashed border-border/50" />
          <div className="border-t border-border/60" />
        </div>

        {values.length > 1 && (
          <div
            className="pointer-events-none absolute left-0 right-0 border-t border-dashed border-sky-400/70"
            style={{ bottom: `${Math.min(100, (avg / scale) * 100)}%` }}
            title={`平均 ${Math.round(avg)} ms`}
          >
            <span className="absolute -top-3.5 left-1 rounded-sm bg-background/80 px-1 font-mono text-[9px] text-sky-400">avg {Math.round(avg)} ms</span>
          </div>
        )}

        <div className="absolute inset-0 flex items-end gap-[2px] px-[2px] pb-[1px]">
          {samples.map((ms, index) => (
            <div
              key={index}
              className={cn(
                'min-w-[2px] flex-1 rounded-t-[1px] transition-[height] duration-150',
                ms == null
                  ? 'border border-dashed border-rose-500/70 bg-rose-500/10'
                  : barTone(ms),
              )}
              style={{ height: `${heightOf(ms)}%` }}
              title={`第 ${index + 1} 包：${ms == null ? '超时丢失' : `${ms} ms`}`}
            />
          ))}
          {Array.from({ length: pending }).map((_, index) => (
            <div
              key={`pending-${index}`}
              className={cn(
                'min-w-[2px] flex-1 rounded-t-[1px] bg-border/60',
                running && index === 0 && 'animate-pulse bg-primary/60',
              )}
              style={{ height: '5%' }}
            />
          ))}
        </div>
      </div>

      <div className="mt-1 flex items-center justify-between font-mono text-[9px] text-muted-foreground">
        <span>0 ms</span>
        <span className="flex items-center gap-3">
          <span className="flex items-center gap-1">
            <i className="size-2 rounded-[1px] bg-emerald-500/85" />
            低延迟
          </span>
          <span className="flex items-center gap-1">
            <i className="size-2 rounded-[1px] bg-amber-500/85" />
            偏高
          </span>
          <span className="flex items-center gap-1">
            <i className="size-2 rounded-[1px] border border-dashed border-rose-500/80 bg-rose-500/15" />
            丢包
          </span>
        </span>
        <span>{scale} ms</span>
      </div>
    </div>
  );
}