// EXPORTS: IConsoleLine, ConsoleTone, IP_SCAN_PORTS, MOCK_SCAN_HOSTS, MOCK_HOPS, ICameraHost, IHop, IP_SCAN_RESULT_HEAD

export type ConsoleTone = 'plain' | 'ok' | 'warn' | 'err' | 'dim';

export interface IConsoleLine {
  id: string;
  text: string;
  tone: ConsoleTone;
}

export const IP_SCAN_PORTS: { port: number; label: string }[] = [
  { port: 80, label: 'HTTP' },
  { port: 554, label: 'RTSP' },
  { port: 8000, label: '海康 SDK' },
  { port: 37777, label: '大华 SDK' },
  { port: 8554, label: 'RTSP 备' },
  { port: 8899, label: '雄迈' },
];

export interface ICameraHost {
  ip: string;
  ports: number[];
  device: string;
  brand: string;
  latency: number;
  risk: 'low' | 'mid' | 'high';
}

export const MOCK_SCAN_HOSTS: ICameraHost[] = [
  { ip: '192.168.1.64', ports: [80, 554, 8000], device: '网络摄像机', brand: '海康威视', latency: 3, risk: 'low' },
  { ip: '192.168.1.65', ports: [80, 554, 37777], device: '网络摄像机', brand: '大华', latency: 4, risk: 'low' },
  { ip: '192.168.1.66', ports: [80, 554], device: '网络摄像机', brand: '宇视', latency: 6, risk: 'low' },
  { ip: '192.168.1.101', ports: [80, 554, 8554], device: '网络摄像机', brand: 'TP-LINK', latency: 9, risk: 'low' },
  { ip: '192.168.1.180', ports: [80, 554, 8899], device: '网络摄像机', brand: '雄迈', latency: 28, risk: 'mid' },
  { ip: '192.168.1.200', ports: [8000, 37777], device: '网络硬盘录像机', brand: '海康 / 大华混接', latency: 5, risk: 'mid' },
  { ip: '192.168.1.25', ports: [80], device: 'Web 管理界面', brand: '通用 IPC', latency: 15, risk: 'high' },
];

export interface IHop {
  hop: number;
  ip: string;
  ms: number[];
  note?: string;
}

export const MOCK_HOPS: IHop[] = [
  { hop: 1, ip: '192.168.1.1', ms: [1, 1, 1], note: '本机网关' },
  { hop: 2, ip: '100.64.0.1', ms: [4, 3, 4], note: '运营商 CGNAT' },
  { hop: 3, ip: '219.158.12.9', ms: [8, 7, 9], note: '骨干出口' },
  { hop: 4, ip: '202.97.65.146', ms: [12, 11, 13] },
  { hop: 5, ip: '61.139.77.34', ms: [15, 16, 15], note: '省网汇聚' },
  { hop: 6, ip: '192.168.1.64', ms: [18, 17, 18], note: '目标设备' },
];

export const IP_SCAN_RESULT_HEAD = ['IP 地址', '开放端口', '识别结果', '品牌', '延迟', '风险'];