// EXPORTS: toCamera, guessBrand, brandFromVendor

import type { BrandKey, ICamera } from '@/data/devices';
import type { IRawDevice } from '@/lib/native';

export function guessBrand(name: string): BrandKey {
  const value = name.toLowerCase();
  if (value.includes('hikvision') || value.includes('海康')) return 'hikvision';
  if (value.includes('dahua') || value.includes('大华')) return 'dahua';
  if (value.includes('uniview') || value.includes('unv') || value.includes('宇视')) return 'uniview';
  if (value.includes('天视通') || value.includes('tvt') || value.includes('topsee') || value.includes('seetong') || value.includes('tpsee')) return 'tvt';
  if (value.includes('水星') || value.includes('mercury')) return 'mercury';
  if (value.includes('tp-link') || value.includes('tplink') || value.includes('vigi') || value.includes('tp-ipc')) return 'tplink';
  if (value.includes('tiandy') || value.includes('天地')) return 'tiandy';
  if (value.includes('xiong') || value.includes('雄迈') || value.includes('netsurveillance')) return 'xiongmai';
  // 型号前缀兜底识别（WS-Discovery 只带回硬件名/型号时使用）
  if (value.startsWith('ds-') || value.includes(' ds-')) return 'hikvision';
  if (/\bdh[-\s]/.test(value) || value.includes('ipc-hf')) return 'dahua';
  if (/\bipc2\d|\bipc3\d/.test(value)) return 'uniview';
  if (/\btl-ipc|\btp\d{3,}/.test(value)) return 'tplink';
  // 天视通（含 ONVIF 里常见的 TD53J61 / TB38M55 / TH38E5 等型号）
  if (/\b(td|tb|th|tw|tr)-?\d/.test(value)) return 'tvt';
  return 'generic';
}

export function brandFromVendor(vendor: string, fallbackText: string): BrandKey {
  const value = vendor || '';
  if (value.includes('海康')) return 'hikvision';
  if (value.includes('大华')) return 'dahua';
  if (value.includes('宇视')) return 'uniview';
  if (value.includes('天视通')) return 'tvt';
  if (value.includes('雄迈')) return 'xiongmai';
  if (value.includes('水星')) return 'mercury';
  if (value.includes('TP-LINK')) return 'tplink';
  if (value.includes('天地伟业')) return 'tiandy';
  return guessBrand(fallbackText);
}

export function toCamera(raw: IRawDevice): ICamera {
  const ports = raw.ports.length > 0 ? raw.ports : [80];
  const vendor = raw.vendor ?? '';
  const kindLabel = raw.kindLabel ?? '未知设备';
  const isCamera = raw.camera === true;
  const model =
    raw.name && raw.name.length > 0 ? raw.name : isCamera ? 'ONVIF 网络摄像机' : `${kindLabel}`;

  const hints = raw.hints ?? '';
  const note = isCamera
    ? hints
      ? `识别依据：${hints}`
      : `开放端口 ${ports.join(', ')}`
    : `${kindLabel}${hints ? ` · ${hints}` : ''}`;

  return {
    id: `rt-${raw.ip}`,
    ip: raw.ip,
    mac: raw.mac && raw.mac !== '—' ? raw.mac : '—',
    brand: brandFromVendor(vendor, `${raw.name ?? ''} ${raw.ip}`),
    model,
    firmware: raw.firmware && raw.firmware !== '—' ? raw.firmware : '—',
    serial: raw.serial && raw.serial !== '—' ? raw.serial : '—',
    protocol: raw.onvif ? 'ONVIF' : vendor === '海康威视' ? 'SADP' : '私有协议',
    onvifPort: ports.includes(80) ? 80 : ports[0],
    rtspPort: ports.includes(554) ? 554 : 0,
    httpPort: ports.includes(80) ? 80 : 0,
    latency: 0,
    status: 'online',
    activated: raw.activated !== false,
    note,
    preview: '',
    real: true,
    kind: raw.kind ?? 'unknown',
    kindLabel,
    camera: isCamera,
    hints,
    channelName: model,
    resolution: '未知',
    dhcp: true,
    mask: '255.255.255.0',
    gateway: '',
    dns: '',
    encode: {
      main: { resolution: '1920×1080', fps: 25, codec: 'H.265', bitrateType: 'VBR', bitrate: 2048, iFrame: 50 },
      sub: { resolution: '704×576', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 512, iFrame: 30 },
    },
    light: { mode: 'auto', white: false, level: 50 },
    osd: { showName: true, name: model, showTime: true, position: '左上' },
  };
}
