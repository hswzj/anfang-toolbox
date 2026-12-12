import type { DeviceStatus } from '@/data/devices';
import { STATUS_META } from '@/lib/status';
import { cn } from '@/lib/utils';

interface StatusDotProps {
  status: DeviceStatus;
  showLabel?: boolean;
  className?: string;
}

export default function StatusDot({ status, showLabel = true, className }: StatusDotProps) {
  const meta = STATUS_META[status];
  return (
    <span className={cn('inline-flex items-center gap-2', className)}>
      <span className="relative flex size-2">
        {status !== 'offline' && (
          <span className={cn('absolute inline-flex size-2 animate-ping rounded-full opacity-50', meta.dot)} />
        )}
        <span className={cn('relative inline-flex size-2 rounded-full', meta.dot)} />
      </span>
      {showLabel && <span className={cn('text-xs', meta.text)}>{meta.label}</span>}
    </span>
  );
}