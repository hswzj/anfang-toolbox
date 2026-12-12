// EXPORTS: STATUS_META, IStatusMeta

import type { DeviceStatus } from '@/data/devices';

export interface IStatusMeta {
  label: string;
  dot: string;
  text: string;
}

export const STATUS_META: Record<DeviceStatus, IStatusMeta> = {
  online: { label: '在线', dot: 'bg-success', text: 'text-success' },
  warning: { label: '需处理', dot: 'bg-warning', text: 'text-warning' },
  offline: { label: '离线', dot: 'bg-destructive', text: 'text-destructive' },
};