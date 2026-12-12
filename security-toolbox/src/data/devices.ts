// EXPORTS: BrandKey, ICamera, IStreamConfig, IBrandMeta, BRAND_META, SCAN_PROTOCOLS, MOCK_SCAN_POOL

export type BrandKey =
  | 'generic'
  | 'hikvision'
  | 'dahua'
  | 'uniview'
  | 'tplink'
  | 'tiandy'
  | 'xiongmai'
  | 'tvt'
  | 'mercury';

export type DeviceStatus = 'online' | 'warning' | 'offline';
export type NightMode = 'auto' | 'on' | 'off';
export type OsdPosition = '左上' | '右上' | '左下' | '右下';

export interface IStreamConfig {
  resolution: string;
  fps: number;
  codec: string;
  bitrateType: 'CBR' | 'VBR';
  bitrate: number;
  iFrame: number;
}

export interface ICamera {
  id: string;
  ip: string;
  mac: string;
  brand: BrandKey;
  model: string;
  firmware: string;
  serial: string;
  protocol: 'ONVIF' | 'SADP' | '私有协议';
  onvifPort: number;
  rtspPort: number;
  httpPort: number;
  latency: number;
  status: DeviceStatus;
  activated: boolean;
  note: string;
  preview: string;
  real?: boolean;
  kind?: string;
  kindLabel?: string;
  camera?: boolean;
  hints?: string;
  channelName: string;
  resolution: string;
  dhcp: boolean;
  mask: string;
  gateway: string;
  dns: string;
  encode: { main: IStreamConfig; sub: IStreamConfig };
  light: { mode: NightMode; white: boolean; level: number };
  osd: { showName: boolean; name: string; showTime: boolean; position: OsdPosition };
}

export interface IBrandMeta {
  label: string;
  short: string;
  dot: string;
}

export const BRAND_META: Record<BrandKey, IBrandMeta> = {
  generic: { label: '通用 ONVIF', short: 'GEN', dot: 'bg-muted-foreground' },
  hikvision: { label: '海康威视', short: 'HIK', dot: 'bg-chart-3' },
  dahua: { label: '大华', short: 'DAH', dot: 'bg-chart-1' },
  uniview: { label: '宇视', short: 'UNV', dot: 'bg-chart-2' },
  tplink: { label: 'TP-LINK', short: 'TPL', dot: 'bg-chart-4' },
  tiandy: { label: '天地伟业', short: 'TDC', dot: 'bg-chart-5' },
  xiongmai: { label: '雄迈', short: 'XME', dot: 'bg-muted-foreground' },
  tvt: { label: '天视通', short: 'TVT', dot: 'bg-chart-2' },
  mercury: { label: '水星', short: 'MER', dot: 'bg-chart-4' },
};

export const SCAN_PROTOCOLS: { key: string; label: string; hint: string }[] = [
  { key: 'onvif', label: 'ONVIF', hint: 'WS-Discovery 组播探测' },
  { key: 'sadp', label: '海康 SADP', hint: '私有搜索协议，可读出 MAC / 型号 / 固件' },
  { key: 'fingerprint', label: '品牌指纹', hint: 'HTTP/RTSP 指纹识别天视通、水星、TP-LINK、雄迈等' },
  { key: 'broadcast', label: '跨网段广播', hint: '网段外补扫' },
];

export const MOCK_SCAN_POOL: ICamera[] = [
  {
    id: 'cam-01',
    ip: '192.168.1.64',
    mac: 'C0:98:E5:3A:1B:7F',
    brand: 'hikvision',
    model: 'DS-2CD3T46WDV3-L',
    firmware: 'V5.7.3 build 220112',
    serial: 'DS-2CD3T46WDV320210812AAWR',
    protocol: 'SADP',
    onvifPort: 80,
    rtspPort: 554,
    httpPort: 80,
    latency: 3,
    status: 'online',
    activated: true,
    note: '西墙立杆 · 4mm 定焦',
    preview: 'preview-3.jpg',
    channelName: '厂区西大门',
    resolution: '2560×1440',
    dhcp: false,
    mask: '255.255.255.0',
    gateway: '192.168.1.1',
    dns: '114.114.114.114',
    encode: {
      main: { resolution: '2560×1440', fps: 25, codec: 'H.265', bitrateType: 'VBR', bitrate: 4096, iFrame: 50 },
      sub: { resolution: '1280×720', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 1024, iFrame: 30 },
    },
    light: { mode: 'auto', white: false, level: 60 },
    osd: { showName: true, name: '厂区西大门', showTime: true, position: '右上' },
  },
  {
    id: 'cam-02',
    ip: '192.168.1.65',
    mac: '3C:EF:8C:22:90:5D',
    brand: 'dahua',
    model: 'DH-IPC-HFW2439M-AS',
    firmware: 'V2.820.0000000.32.R',
    serial: '5J0A1B2C3D4E5F60',
    protocol: 'ONVIF',
    onvifPort: 80,
    rtspPort: 554,
    httpPort: 80,
    latency: 4,
    status: 'online',
    activated: true,
    note: '地下车库入口 · 全彩',
    preview: 'preview-1.jpg',
    channelName: '车库入口',
    resolution: '1920×1080',
    dhcp: true,
    mask: '255.255.255.0',
    gateway: '192.168.1.1',
    dns: '192.168.1.1',
    encode: {
      main: { resolution: '1920×1080', fps: 25, codec: 'H.265', bitrateType: 'CBR', bitrate: 3072, iFrame: 50 },
      sub: { resolution: '704×576', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 512, iFrame: 30 },
    },
    light: { mode: 'on', white: true, level: 80 },
    osd: { showName: true, name: '车库入口', showTime: true, position: '左上' },
  },
  {
    id: 'cam-03',
    ip: '192.168.1.66',
    mac: '00:1A:2B:3C:4D:5E',
    brand: 'uniview',
    model: 'IPC2124SR3-ADPF28',
    firmware: 'V7.1.6 build 230428',
    serial: '2102350ABCDEF01234',
    protocol: 'ONVIF',
    onvifPort: 80,
    rtspPort: 554,
    httpPort: 80,
    latency: 6,
    status: 'online',
    activated: true,
    note: '仓库 A 区通道',
    preview: 'preview-2.jpg',
    channelName: '仓库A通道',
    resolution: '1920×1080',
    dhcp: false,
    mask: '255.255.255.0',
    gateway: '192.168.1.1',
    dns: '223.5.5.5',
    encode: {
      main: { resolution: '1920×1080', fps: 25, codec: 'H.265', bitrateType: 'VBR', bitrate: 2560, iFrame: 50 },
      sub: { resolution: '1280×720', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 768, iFrame: 30 },
    },
    light: { mode: 'auto', white: false, level: 50 },
    osd: { showName: true, name: '仓库A通道', showTime: true, position: '左下' },
  },
  {
    id: 'cam-04',
    ip: '192.168.1.101',
    mac: '9C:A2:F4:11:7B:02',
    brand: 'tplink',
    model: 'TL-IPC544EP-WB4',
    firmware: '1.0.5 Build 230612',
    serial: 'TP7C1A2B3C4D5E',
    protocol: 'ONVIF',
    onvifPort: 2020,
    rtspPort: 554,
    httpPort: 80,
    latency: 9,
    status: 'online',
    activated: true,
    note: '东侧围栏 · PoE 供电',
    preview: 'preview-3.jpg',
    channelName: '东侧围栏',
    resolution: '2560×1440',
    dhcp: true,
    mask: '255.255.255.0',
    gateway: '192.168.1.1',
    dns: '192.168.1.1',
    encode: {
      main: { resolution: '2560×1440', fps: 20, codec: 'H.265', bitrateType: 'VBR', bitrate: 3584, iFrame: 40 },
      sub: { resolution: '640×480', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 384, iFrame: 30 },
    },
    light: { mode: 'auto', white: false, level: 40 },
    osd: { showName: true, name: '东侧围栏', showTime: false, position: '右上' },
  },
  {
    id: 'cam-05',
    ip: '192.168.1.102',
    mac: '4C:BD:8F:66:A0:31',
    brand: 'tiandy',
    model: 'TC-C52EN',
    firmware: 'V5.5.0 build 221108',
    serial: 'TC5C2EN20230118',
    protocol: 'ONVIF',
    onvifPort: 80,
    rtspPort: 554,
    httpPort: 80,
    latency: 12,
    status: 'warning',
    activated: false,
    note: 'ONVIF 已开启但未创建管理员账号',
    preview: 'preview-1.jpg',
    channelName: '物料通道',
    resolution: '1920×1080',
    dhcp: true,
    mask: '255.255.255.0',
    gateway: '192.168.1.1',
    dns: '192.168.1.1',
    encode: {
      main: { resolution: '1920×1080', fps: 25, codec: 'H.264', bitrateType: 'CBR', bitrate: 2048, iFrame: 50 },
      sub: { resolution: '704×576', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 512, iFrame: 30 },
    },
    light: { mode: 'auto', white: false, level: 50 },
    osd: { showName: false, name: '物料通道', showTime: true, position: '左上' },
  },
  {
    id: 'cam-06',
    ip: '192.168.1.180',
    mac: '00:12:16:9F:33:4A',
    brand: 'xiongmai',
    model: 'XM-JPR3400',
    firmware: 'V21.0.1.20230510',
    serial: 'XM3400A0012B3C4',
    protocol: '私有协议',
    onvifPort: 8899,
    rtspPort: 554,
    httpPort: 34567,
    latency: 28,
    status: 'warning',
    activated: true,
    note: '与 192.168.1.180 网关不一致，建议核对掩码',
    preview: 'preview-2.jpg',
    channelName: '旧仓库',
    resolution: '1280×720',
    dhcp: false,
    mask: '255.255.0.0',
    gateway: '192.168.0.1',
    dns: '114.114.114.114',
    encode: {
      main: { resolution: '1280×720', fps: 25, codec: 'H.264', bitrateType: 'CBR', bitrate: 1536, iFrame: 50 },
      sub: { resolution: '640×480', fps: 15, codec: 'H.264', bitrateType: 'CBR', bitrate: 256, iFrame: 30 },
    },
    light: { mode: 'off', white: false, level: 30 },
    osd: { showName: true, name: '旧仓库', showTime: true, position: '右下' },
  },
];