import { ChevronRight, Radar } from 'lucide-react';
import { Checkbox } from '@/components/ui/checkbox';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import StatusDot from '@/components/StatusDot';
import { BRAND_META, type ICamera } from '@/data/devices';
import { cn } from '@/lib/utils';

interface DeviceTableProps {
  devices: ICamera[];
  scanning: boolean;
  onOpen: (device: ICamera) => void;
  filtered?: boolean;
  selected: Set<string>;
  onToggleSelect: (id: string) => void;
}

function InactiveBadge() {
  return (
    <span className="shrink-0 rounded-sm border border-warning/50 bg-warning/10 px-1.5 py-0.5 font-mono text-[10px] leading-none text-warning">
      未激活
    </span>
  );
}

export default function DeviceTable({
  devices,
  scanning,
  onOpen,
  filtered = false,
  selected,
  onToggleSelect,
}: DeviceTableProps) {
  if (devices.length === 0) {
    return (
      <div className="flex min-h-[300px] flex-col items-center justify-center px-6 py-14 text-center">
        <div className="relative grid size-16 place-items-center rounded-full border border-border bg-card">
          <Radar className={cn('size-7 text-muted-foreground', scanning && 'animate-pulse text-primary')} />
        </div>
        <p className="mt-5 text-sm font-medium text-foreground">
          {scanning ? '正在监听设备应答…' : filtered ? '未发现摄像头' : '尚未发现设备'}
        </p>
        <p className="mt-2 max-w-md text-xs leading-relaxed text-muted-foreground">
          {scanning
            ? '正在并行发送 WS-Discovery / SADP 组播探测，并并发扫描端口与指纹识别。'
            : filtered
              ? '本网段响应设备均未通过摄像头指纹校验，可切换到「全部设备」查看它们。'
              : '选择网卡与扫描范围后点击「开始扫描」，可发现支持 ONVIF 及主流私有协议的网络摄像机。'}
        </p>
        {!scanning && (
          <p className="mt-5 font-mono text-[11px] text-muted-foreground/80">
            提示：设备与手机需处于同一 Wi-Fi 网段，跨网段请启用「跨网段广播」
          </p>
        )}
      </div>
    );
  }

  return (
    <>
      <div className="divide-y divide-border md:hidden">
        {devices.map((device) => {
          const brand = BRAND_META[device.brand];
          const checked = selected.has(device.id);
          return (
            <div
              key={device.id}
              className={cn(
                'flex w-full items-center gap-2 px-4 py-3 active:bg-accent/50',
                checked && 'bg-primary/[0.06]',
              )}
            >
              <Checkbox
                checked={checked}
                disabled={device.camera === false}
                onCheckedChange={() => onToggleSelect(device.id)}
                className="size-4 shrink-0"
                aria-label={`选择 ${device.ip}`}
              />
              <button
                type="button"
                onClick={() => onOpen(device)}
                className="flex min-w-0 flex-1 items-center gap-3 text-left"
              >
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2">
                    <StatusDot status={device.status} showLabel={false} />
                    <span className="font-mono text-sm text-foreground">{device.ip}</span>
                    {!device.activated && <InactiveBadge />}
                    {device.camera === false ? (
                      <span className="ml-auto shrink-0 rounded-sm border border-warning/40 bg-warning/10 px-1.5 py-0.5 font-mono text-[10px] text-warning">
                        {device.kindLabel ?? '非摄像头'}
                      </span>
                    ) : (
                      <span className="ml-auto flex items-center gap-1.5 font-mono text-[10px] text-muted-foreground">
                        <span className={cn('size-1.5 rounded-full', brand.dot)} />
                        {brand.short}
                      </span>
                    )}
                  </div>
                  <div className="mt-1 truncate text-[12px] text-foreground/80">
                    {device.camera !== false ? `${brand.label} · ${device.model}` : device.model}
                  </div>
                  <div className="mt-1 flex min-w-0 items-center gap-1.5 font-mono text-[10px] text-muted-foreground">
                    <span className="shrink-0">{device.protocol}</span>
                    <span className="shrink-0 text-border">/</span>
                    <span className="shrink-0">{device.real ? '待测' : `${device.latency} ms`}</span>
                    <span className="shrink-0 text-border">/</span>
                    <span className="min-w-0 truncate">{device.note}</span>
                  </div>
                </div>
              </button>
              <ChevronRight className="size-4 shrink-0 text-muted-foreground" />
            </div>
          );
        })}
      </div>

      <div className="hidden w-full overflow-x-auto md:block">
        <Table className="min-w-[900px]">
          <TableHeader>
            <TableRow className="hover:bg-transparent">
              <TableHead className="w-[36px]" />
              <TableHead className="w-[92px] whitespace-nowrap">状态</TableHead>
              <TableHead className="whitespace-nowrap">IP 地址</TableHead>
              <TableHead className="whitespace-nowrap">MAC 地址</TableHead>
              <TableHead className="whitespace-nowrap">品牌</TableHead>
              <TableHead className="whitespace-nowrap">设备型号</TableHead>
              <TableHead className="whitespace-nowrap">固件版本</TableHead>
              <TableHead className="whitespace-nowrap">协议</TableHead>
              <TableHead className="w-[120px] whitespace-nowrap">延迟</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {devices.map((device) => {
              const brand = BRAND_META[device.brand];
              const checked = selected.has(device.id);
              return (
                <TableRow
                  key={device.id}
                  onClick={() => onOpen(device)}
                  className={cn(
                    'cursor-pointer border-border/70 hover:bg-accent/50',
                    checked && 'bg-primary/[0.06]',
                  )}
                >
                  <TableCell onClick={(event) => event.stopPropagation()}>
                    <Checkbox
                      checked={checked}
                      disabled={device.camera === false}
                      onCheckedChange={() => onToggleSelect(device.id)}
                      className="size-4"
                      aria-label={`选择 ${device.ip}`}
                    />
                  </TableCell>
                  <TableCell>
                    <StatusDot status={device.status} />
                  </TableCell>
                  <TableCell className="whitespace-nowrap font-mono text-xs text-foreground">
                    <span className="flex items-center gap-1.5">
                      {device.ip}
                      {!device.activated && <InactiveBadge />}
                    </span>
                  </TableCell>
                  <TableCell className="font-mono text-[11px] text-muted-foreground">{device.mac}</TableCell>
                  <TableCell>
                    <span className="flex items-center gap-2 text-xs">
                      <span className={cn('size-1.5 rounded-full', brand.dot)} />
                      {brand.label}
                    </span>
                  </TableCell>
                  <TableCell className="max-w-[220px]">
                    <span className="block truncate text-xs text-foreground">{device.model}</span>
                    <span className="block truncate text-[11px] text-muted-foreground">{device.note}</span>
                  </TableCell>
                  <TableCell className="whitespace-nowrap font-mono text-[11px] text-muted-foreground">
                    {device.firmware}
                  </TableCell>
                  <TableCell>
                    <span className="rounded-sm border border-border px-1.5 py-0.5 font-mono text-[10px] uppercase tracking-wider text-muted-foreground">
                      {device.protocol}
                    </span>
                    {device.camera === false && (
                      <span className="ml-1.5 rounded-sm border border-warning/40 bg-warning/10 px-1.5 py-0.5 font-mono text-[10px] text-warning">
                        {device.kindLabel ?? '非摄像头'}
                      </span>
                    )}
                  </TableCell>
                  <TableCell>
                    {device.real ? (
                      <span className="font-mono text-[11px] text-muted-foreground">待测</span>
                    ) : (
                      <div className="flex items-center gap-2">
                        <span
                          className={cn(
                            'w-9 font-mono text-xs tabular-nums',
                            device.latency > 20 ? 'text-warning' : 'text-foreground',
                          )}
                        >
                          {device.latency} ms
                        </span>
                        <span className="h-1 w-10 overflow-hidden rounded-full bg-border">
                          <span
                            className={cn(
                              'block h-full rounded-full',
                              device.latency > 20 ? 'bg-warning' : 'bg-success',
                            )}
                            style={{ width: `${Math.min(100, device.latency * 3)}%` }}
                          />
                        </span>
                      </div>
                    )}
                  </TableCell>
                </TableRow>
              );
            })}
          </TableBody>
        </Table>
      </div>
    </>
  );
}
