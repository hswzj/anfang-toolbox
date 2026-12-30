// EXPORTS: IRawDevice, IMacInfo, IIsapiData, IIsapiEvent, IBatchEvent, nativeBatch, nativeIsapiAuth, nativeIsapiInfo, nativeIsapiSet, IOnvifInfo, IOnvifEvent, IPreviewState, IProbeResult, IUsbDevice, IUpdateInfo, hasNative, subscribeNative, nativeScan, nativeIpScan, nativePing, nativeTracert, nativeStop, nativeOpenUrl, nativeOnvifConnect, nativeOnvifRefresh, nativeOnvifSet, nativePreviewStart, nativePreviewMove, nativePreviewStop, nativePtz, nativePtzStop, nativeUsbList, nativeUvcOpen, nativeWifiInfo, nativeWifiScan, nativeWifiScanList, nativeRtspProbe, nativeCheckUpdate, nativeDownloadUpdate, nativeInstallUpdate, nativeSetUpdateSource, nativeGetUpdateSource

import { ipPrefix, isValidIPv4 } from '@/lib/net';

export interface IRawDevice {
  ip: string;
  ports: number[];
  onvif: boolean;
  name: string;
  mac?: string;
  firmware?: string;
  serial?: string;
  vendor?: string;
  kind?: string;
  kindLabel?: string;
  score?: number;
  camera?: boolean;
  hints?: string;
  /** 海康设备真实激活状态（来自 SADP <Activated> 或 /SDK/activateStatus）；缺省表示未知 */
  activated?: boolean;
}

/** IP 扫描中由 MAC（ARP / SADP）+ 离线 OUI 库 + 端口融合得出的设备识别结果 */
export interface IMacInfo {
  ip: string;
  busy: boolean;
  mac: string;
  vendor: string;
  brand: string;
  kind: string;
  kindLabel: string;
  confidence: 'high' | 'medium' | 'low';
  source: 'ARP' | 'SADP';
  hint: string;
  randomized: boolean;
}

/** GitHub Release 在线更新状态事件 */
export interface IUpdateInfo {
  action: 'check' | 'download' | 'install';
  state: 'checking' | 'available' | 'uptodate' | 'downloading' | 'downloaded' | 'installing' | 'installed' | 'error';
  currentVersion?: string;
  latestVersion?: string;
  tag?: string;
  apkName?: string;
  apkSize?: number;
  publishedAt?: string;
  note?: string;
  progress?: number;
  bytes?: number;
  total?: number;
  message?: string;
  canInstall?: boolean;
  /** 本次结果的更新源名称（如 wzj423.wicp.net:8088 / GitHub） */
  source?: string;
  /** 本次结果的更新源清单地址 */
  sourceUrl?: string;
}
export type IUpdateEvent = IUpdateInfo;

export interface IOnvifInfo {
  manufacturer: string;
  model: string;
  firmware: string;
  serial: string;
  hardware: string;
  profileToken: string;
  mediaUrl: string;
  imagingUrl: string;
  network: { ip: string; prefix: string; gateway: string; dhcp: boolean };
  encoder: { width: number; height: number; fps: number; bitrate: number; encoding: string };
  osd: { text: string; position: string; supported: boolean };
  imaging: { irCut: string };
  /** 补光灯（红外/白光）能力与当前模式，海康由 ISAPI 读取 */
  light?: { mode: string; supported: boolean; modes?: string; whiteBrightness?: number; irBrightness?: number };
  /** ONVIF 用户列表：读到即说明当前账号是管理员级，可改密码/恢复出厂 */
  users?: { supported: boolean; writable?: boolean; list: Array<{ name: string; level: string }> };
  /** 维护信息：设备时间 / 运行时长 / 对时方式（海康 ISAPI） */
  maint?: {
    timeMode: string;
    localTime: string;
    timeZone: string;
    uptime: number;
    ntpServer: string;
    /** 设备是否提供时间服务（ONVIF GetSystemDateAndTime） */
    supported?: boolean;
  };
  streamUri?: string;
  ptz?: { supported: boolean; zoom: boolean; token: string };
}

export interface IPreviewState {
  state: 'connecting' | 'playing' | 'error' | 'stopped';
  message: string;
  width: number;
  height: number;
}

export interface IUsbEndpointInfo {
  id: number;
  cls: number;
  sub: number;
  proto: number;
  endpoints: number;
}

export interface IUsbDevice {
  name: string;
  vid: number;
  pid: number;
  cls: number;
  product: string;
  manufacturer: string;
  uvc: boolean;
  videoInterfaces: number;
  iso: boolean;
  bulk: boolean;
  /** USB 权限是否已授予（EMUI 上 requestPermission 经常直接返回拒绝，这里直接看真实状态） */
  perm?: boolean;
  interfaces: IUsbEndpointInfo[];
}

/** 海康 ISAPI 读到的真实配置（比 ONVIF 准：这台机器 ONVIF 报 H264，实际是 H.265） */
export interface IIsapiData {
  manufacturer: string;
  model: string;
  firmware: string;
  serial: string;
  hardware: string;
  channelName: string;
  encoder: { width: number; height: number; fps: number; bitrate: number; encoding: string };
  osd: { text: string; position: string; positionX: number; positionY: number; enabled: boolean; supported: boolean };
  maint?: { timeMode: string; localTime: string; timeZone: string; uptime: number; ntpServer: string };
  light?: { mode: string; supported: boolean; modes?: string; whiteBrightness?: number; irBrightness?: number };
  via: string;
}

export interface IIsapiEvent {
  ip: string;
  action: 'info' | 'set' | 'password';
  ok: boolean;
  message: string;
  /** 原生层以字符串回传，前端自行 JSON.parse（避免嵌套 JSON 解析失败） */
  data: IIsapiData | string | null;
  /** 命中可用的密码（设备管理员），供后续下发复用 */
  pass?: string;
}

export interface IBatchEvent {
  action: string;
  ip: string;
  state: 'running' | 'ok' | 'fail' | 'done';
  message: string;
  done: number;
  total: number;
}

export interface IProbeResult {
  ok: boolean;
  ip: string;
  url: string;
  message: string;
  needsAuth: boolean;
  tried: string[];
}

export interface IOnvifEvent {
  ip: string;
  action: 'connect' | 'set' | 'ptz' | 'refresh' | 'password';
  ok: boolean;
  message: string;
  data: IOnvifInfo | null;
}

export type NativeKind =
  | 'device'
  | 'line'
  | 'done'
  | 'host'
  | 'onvif'
  | 'ip'
  | 'ipmac'
  | 'update'
  | 'preview'
  | 'previewlog'
  | 'previewclose'
  | 'isapi'
  | 'batch'
  | 'probe';
export type NativeTone = 'plain' | 'ok' | 'warn' | 'err' | 'dim';

interface NativePayload {
  kind: NativeKind;
  task: string;
  text: string;
  tone: NativeTone;
  onvif?: IOnvifEvent;
  ip?: string;
  busy?: boolean;
  ports?: number[];
  kindLabel?: string;
  hostKind?: string;
  mac?: string;
  macs?: IMacInfo[];
  done?: number;
  update?: IUpdateEvent;
  preview?: IPreviewState;
  previewLog?: string;
  isapi?: IIsapiEvent;
  batch?: IBatchEvent;
  probe?: IProbeResult;
}

type Listener = (payload: NativePayload) => void;

declare global {
  interface Window {
    AndroidBridge?: {
      scanDevices: (prefix: string) => void;
      ipScan: (prefix: string) => void;
      ping: (host: string, count: number) => void;
      tracert: (host: string) => void;
      stop: () => void;
      openUrl: (url: string) => void;
      localIp: () => string;
      version: () => string;
      onvifConnect: (ip: string, user: string, pass: string) => void;
      onvifRefresh: (ip: string, user: string, pass: string) => void;
      onvifSet: (ip: string, what: string, payload: string) => void;
      isapiInfo: (ip: string, user: string, pass: string, others: string) => void;
      isapiAuth: (ip: string, pass: string) => void;
      jsError: (where: string, message: string) => void;
      isapiSet: (ip: string, user: string, pass: string, others: string, what: string, payload: string) => void;
      previewStart: (url: string, user: string, pass: string, x: number, y: number, w: number, h: number) => void;
      previewMove: (x: number, y: number, w: number, h: number) => void;
      previewStop: () => void;
      ptzMove: (ip: string, pan: number, tilt: number, zoom: number) => void;
      ptzStopMove: (ip: string) => void;
      usbList: () => string;
      openUvc: () => void;
      wifiInfo: () => string;
      wifiScan: () => void;
      wifiScanList: () => string;
      wifiLive: () => string;
      rtspProbe: (ip: string, port: number, user: string, pass: string, paths: string) => void;
      setTheme?: (mode: string) => void;
      theme?: () => string;
      checkUpdate?: () => void;
      autoCheckUpdate?: () => void;
      downloadUpdate?: () => void;
      installUpdate?: () => void;
      setUpdateSource?: (url: string) => void;
      getUpdateSource?: () => string;
      batchOp?: (op: string, devices: string, params: string) => void;
    };
    __native?: {
      onDevice: (task: string, json: string) => void;
      onLine: (task: string, text: string, tone: string) => void;
      onDone: (task: string) => void;
      onHost: (task: string, json: string) => void;
      onOnvif: (json: string) => void;
      onIp: (json: string) => void;
      onIpMac: (json: string) => void;
      onUpdate: (json: string) => void;
      onPreview: (json: string) => void;
      onPreviewLog: (json: string) => void;
      onPreviewClose: () => void;
      onIsapi: (json: string) => void;
      onBatch: (json: string) => void;
      onProbe: (json: string) => void;
    };
  }
}

const listeners = new Set<Listener>();

function emit(payload: NativePayload) {
  listeners.forEach((fn) => fn(payload));
}

function install() {
  if (typeof window === 'undefined' || window.__native) return;
  window.__native = {
    onDevice: (task, json) => emit({ kind: 'device', task, text: json, tone: 'plain' }),
    onLine: (task, text, tone) => emit({ kind: 'line', task, text, tone: tone as NativeTone }),
    onDone: (task) => emit({ kind: 'done', task, text: '', tone: 'plain' }),
    onHost: (task, json) => emit({ kind: 'host', task, text: json, tone: 'plain' }),
    onIp: (json) => {
      try {
        const parsed = JSON.parse(json) as {
          ip: string;
          busy: boolean;
          ports: number[];
          kind: string;
          kindLabel: string;
          mac?: string;
          done: number;
        };
        emit({
          kind: 'ip',
          task: 'ipscan',
          text: parsed.ip,
          tone: parsed.busy ? 'ok' : 'dim',
          ip: parsed.ip,
          busy: parsed.busy,
          ports: parsed.ports,
          hostKind: parsed.kind,
          kindLabel: parsed.kindLabel,
          mac: parsed.mac ?? '',
          done: parsed.done,
        });
      } catch {
        // 忽略单条解析失败
      }
    },
    onIpMac: (json) => {
      try {
        const parsed = JSON.parse(json) as IMacInfo[];
        if (Array.isArray(parsed)) {
          emit({
            kind: 'ipmac',
            task: 'ipscan',
            text: '',
            tone: 'dim',
            macs: parsed,
          });
        }
      } catch {
        // 忽略单批解析失败
      }
    },
    onUpdate: (json) => {
      try {
        const parsed = JSON.parse(json) as IUpdateEvent;
        emit({ kind: 'update', task: 'update', text: parsed.message ?? '', tone: 'dim', update: parsed });
      } catch {
        // 忽略解析失败
      }
    },
    onPreview: (json) => {
      try {
        const parsed = JSON.parse(json) as IPreviewState;
        emit({ kind: 'preview', task: 'preview', text: parsed.message, tone: parsed.state === 'error' ? 'err' : 'dim', preview: parsed });
      } catch {
        // 忽略解析失败
      }
    },
    onPreviewLog: (json) => {
      try {
        const parsed = JSON.parse(json) as { line: string };
        emit({ kind: 'previewlog', task: 'preview', text: parsed.line, tone: 'dim', previewLog: parsed.line });
      } catch {
        // 忽略解析失败
      }
    },
    onPreviewClose: () => emit({ kind: 'previewclose', task: 'preview', text: '', tone: 'dim' }),
    onIsapi: (json) => {
      try {
        const parsed = JSON.parse(json) as IIsapiEvent;
        emit({ kind: 'isapi', task: 'isapi', text: parsed.message, tone: parsed.ok ? 'ok' : 'err', isapi: parsed });
      } catch {
        emit({ kind: 'isapi', task: 'isapi', text: 'ISAPI 返回数据解析失败', tone: 'err' });
      }
    },
    onBatch: (json) => {
      try {
        const parsed = JSON.parse(json) as IBatchEvent;
        emit({
          kind: 'batch',
          task: 'batch',
          text: parsed.message,
          tone: parsed.state === 'fail' ? 'err' : parsed.state === 'ok' ? 'ok' : 'dim',
          batch: parsed,
        });
      } catch {
        // 忽略解析失败
      }
    },
    onProbe: (json) => {
      try {
        const parsed = JSON.parse(json) as IProbeResult;
        emit({ kind: 'probe', task: 'probe', text: parsed.message, tone: parsed.ok ? 'ok' : 'dim', probe: parsed });
      } catch {
        // 忽略解析失败
      }
    },
    onOnvif: (json) => {
      try {
        const parsed = JSON.parse(json) as IOnvifEvent;
        emit({ kind: 'onvif', task: 'onvif', text: parsed.message, tone: parsed.ok ? 'ok' : 'err', onvif: parsed });
      } catch {
        emit({ kind: 'onvif', task: 'onvif', text: '设备返回数据解析失败', tone: 'err' });
      }
    },
  };
}

install();

export function hasNative(): boolean {
  return typeof window !== 'undefined' && typeof window.AndroidBridge !== 'undefined';
}

export function subscribeNative(fn: Listener): () => void {
  listeners.add(fn);
  return () => {
    listeners.delete(fn);
  };
}

export function nativeScan(prefix: string) {
  window.AndroidBridge?.scanDevices(prefix);
}

export function nativeIpScan(prefix: string) {
  window.AndroidBridge?.ipScan(prefix);
}

export function nativePing(host: string, count: number) {
  window.AndroidBridge?.ping(host, count);
}

export function nativeTracert(host: string) {
  window.AndroidBridge?.tracert(host);
}

export function nativeStop() {
  window.AndroidBridge?.stop();
}

export function nativeCheckUpdate() {
  window.AndroidBridge?.checkUpdate?.();
}

export function nativeAutoCheckUpdate() {
  window.AndroidBridge?.autoCheckUpdate?.();
}

export function nativeDownloadUpdate() {
  window.AndroidBridge?.downloadUpdate?.();
}

export function nativeInstallUpdate() {
  window.AndroidBridge?.installUpdate?.();
}

/** 修改更新源（version.json 地址；传空串恢复默认个人源），原生侧保存后立即重新检查。 */
export function nativeSetUpdateSource(url: string) {
  window.AndroidBridge?.setUpdateSource?.(url);
}

/** 读取当前生效的更新源地址。 */
export function nativeGetUpdateSource(): string {
  try {
    return window.AndroidBridge?.getUpdateSource?.() ?? '';
  } catch {
    return '';
  }
}

export function nativeOpenUrl(url: string) {
  window.AndroidBridge?.openUrl(url);
}

export function nativeOnvifConnect(ip: string, user: string, pass: string) {
  window.AndroidBridge?.onvifConnect(ip, user, pass);
}

export function nativeOnvifRefresh(ip: string, user: string, pass: string) {
  window.AndroidBridge?.onvifRefresh(ip, user, pass);
}

export function nativeOnvifSet(ip: string, what: string, payload: Record<string, unknown>) {
  window.AndroidBridge?.onvifSet(ip, what, JSON.stringify(payload));
}

export function nativeIsapiAuth(ip: string, pass: string) {
  window.AndroidBridge?.isapiAuth(ip, pass);
}

export function nativeIsapiInfo(ip: string, user: string, pass: string, others: string[] = []) {
  window.AndroidBridge?.isapiInfo(ip, user, pass, JSON.stringify(others));
}

/** 批量操作：op = activate（批量激活）/ ip（批量改 IP）/ password（批量改密码）。 */
export function nativeBatch(
  op: string,
  devices: { ip: string; brand: string }[],
  params: Record<string, unknown>,
) {
  window.AndroidBridge?.batchOp?.(op, JSON.stringify(devices), JSON.stringify(params));
}

export function nativeIsapiSet(
  ip: string,
  user: string,
  pass: string,
  what: string,
  payload: Record<string, unknown>,
  others: string[] = [],
) {
  window.AndroidBridge?.isapiSet(ip, user, pass, JSON.stringify(others), what, JSON.stringify(payload));
}

export function nativePreviewStart(
  url: string,
  user: string,
  pass: string,
  rect: { x: number; y: number; w: number; h: number },
) {
  window.AndroidBridge?.previewStart(url, user, pass, rect.x, rect.y, rect.w, rect.h);
}

export function nativePreviewMove(rect: { x: number; y: number; w: number; h: number }) {
  window.AndroidBridge?.previewMove(rect.x, rect.y, rect.w, rect.h);
}

export function nativePreviewStop() {
  window.AndroidBridge?.previewStop();
}

export function nativePtz(ip: string, pan: number, tilt: number, zoom: number) {
  window.AndroidBridge?.ptzMove(ip, pan, tilt, zoom);
}

export function nativePtzStop(ip: string) {
  window.AndroidBridge?.ptzStopMove(ip);
}

export function nativeRtspProbe(ip: string, port: number, user: string, pass: string, paths: string[]) {
  window.AndroidBridge?.rtspProbe(ip, port, user, pass, paths.join('\n'));
}

export interface IWifiInfo {
  enabled: boolean;
  connected?: boolean;
  ssid?: string;
  bssid?: string;
  rssi?: number;
  frequency?: number;
  channel?: number;
  band?: string;
  linkSpeed?: number;
  maxSpeed?: number;
  ip?: string;
  hidden?: boolean;
  state?: string;
  wifiStandard?: string;
  error?: string;
}

export interface IWifiAp {
  ssid: string;
  bssid: string;
  rssi: number;
  frequency: number;
  channel: number;
  band: string;
  capabilities: string;
}

/** 当前联网网段（IPv4 前三段）：优先取本机活动网卡地址，其次取当前 WiFi 的 IP。 */
export function nativeSubnetPrefix(): string | null {
  if (!hasNative()) return null;
  try {
    const candidates = [nativeWifiInfo()?.ip, window.AndroidBridge?.localIp?.()];
    for (const candidate of candidates) {
      const ip = candidate?.trim();
      if (ip && isValidIPv4(ip)) return ipPrefix(ip);
    }
  } catch {
    // 个别 ROM 上桥接调用可能抛异常，交给调用方回退默认网段
  }
  return null;
}

export function nativeWifiInfo(): IWifiInfo | null {
  try {
    const raw = window.AndroidBridge?.wifiInfo();
    if (!raw) return null;
    return JSON.parse(raw) as IWifiInfo;
  } catch {
    return null;
  }
}

export function nativeWifiScan() {
  try {
    window.AndroidBridge?.wifiScan();
  } catch {
    // 浏览器环境忽略
  }
}

export function nativeWifiScanList(): IWifiAp[] {
  try {
    const raw = window.AndroidBridge?.wifiScanList();
    if (!raw) return [];
    const parsed = JSON.parse(raw) as IWifiAp[];
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export interface IWifiLive {
  info: IWifiInfo | null;
  aps: IWifiAp[];
}

/** 实时扫描：一次跨桥同时取连接信息 + 附近 AP 列表（1 秒一次不卡 UI）。 */
export function nativeWifiLive(): IWifiLive {
  try {
    const raw = window.AndroidBridge?.wifiLive?.();
    if (!raw) return { info: null, aps: [] };
    const parsed = JSON.parse(raw) as IWifiLive;
    return {
      info: parsed?.info ?? null,
      aps: Array.isArray(parsed?.aps) ? parsed.aps : [],
    };
  } catch {
    return { info: null, aps: [] };
  }
}

/** 打开原生 USB(UVC) 采集卡画面（跳原生 Activity）。 */
export function nativeUvcOpen(): boolean {
  try {
    const bridge = window.AndroidBridge;
    if (!bridge?.openUvc) return false;
    bridge.openUvc();
    return true;
  } catch {
    return false;
  }
}

export function nativeUsbList(): IUsbDevice[] {
  try {
    const raw = window.AndroidBridge?.usbList();
    if (!raw) return [];
    const parsed = JSON.parse(raw) as IUsbDevice[];
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export function parseRawDevice(json: string): IRawDevice | null {
  try {
    return JSON.parse(json) as IRawDevice;
  } catch {
    return null;
  }
}