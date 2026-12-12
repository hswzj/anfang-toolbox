// EXPORTS: loadDevices, saveDevices

import type { ICamera } from '@/data/devices';

const NS = 'security-toolbox';
const KEY = `${NS}:devices`;

export function loadDevices(): ICamera[] {
  try {
    const raw = localStorage.getItem(KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as ICamera[];
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export function saveDevices(devices: ICamera[]): void {
  try {
    localStorage.setItem(KEY, JSON.stringify(devices));
  } catch {
    /* 隐私模式下静默降级 */
  }
}