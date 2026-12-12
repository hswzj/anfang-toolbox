import { useMemo, useState, type ReactNode } from 'react';
import {
  AlertTriangle,
  CheckCircle2,
  MonitorPlay,
  Plug,
  RefreshCw,
  Usb,
  Zap,
} from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { hasNative, nativeUsbList, nativeUvcOpen, type IUsbDevice } from '@/lib/native';
import { cn } from '@/lib/utils';

const CLASS_NAME: Record<number, string> = {
  0: '按接口定义',
  1: '音频',
  2: '通信',
  3: 'HID（键鼠）',
  6: '静态图像',
  7: '打印机',
  8: '大容量存储（U 盘）',
  9: 'USB Hub',
  10: 'CD-ROM',
  14: '视频（UVC 采集）',
  224: '无线 / 厂商自定义',
  239: '复合设备',
  255: '厂商自定义',
};

function diagnose(device: IUsbDevice): { tone: 'ok' | 'warn' | 'err'; title: string; detail: string } {
  if (device.uvc) {
    return {
      tone: 'ok',
      title: 'UVC 采集卡',
      detail: device.iso
        ? '视频走等时端点，本机已内置原生 UVC 驱动（libuvc），可以直接出画面，点右侧「打开采集画面」。'
        : '视频走 bulk 端点，原生驱动同样支持，点右侧「打开采集画面」即可。',
    };
  }
  if (device.cls === 8) {
    return {
      tone: 'warn',
      title: 'U 盘 / 移动存储',
      detail: '这是大容量存储设备，不是视频采集设备。如果插的是采集卡，请确认转接头工作在 OTG 主机模式且供电充足。',
    };
  }
  return {
    tone: 'err',
    title: '非视频采集设备',
    detail: '该设备没有视频类（class 14）接口，无法提供 HDMI 画面。',
  };
}

export default function CapturePage() {
  const native = hasNative();
  const [devices, setDevices] = useState<IUsbDevice[]>(() => (native ? nativeUsbList() : []));
  const [loaded] = useState(() => native);

  const refresh = () => {
    if (!native) return;
    const list = nativeUsbList();
    setDevices(list);
    if (list.length === 0) toast.info('未检测到 USB 设备');
    else toast.success(`检测到 ${list.length} 个 USB 设备`);
  };

  const uvcCount = useMemo(() => devices.filter((item) => item.uvc).length, [devices]);

  const openCapture = () => {
    if (!native) {
      toast.error('浏览器里读不到 USB 口，请在 App 内打开');
      return;
    }
    if (uvcCount === 0) {
      toast.error('还没有检测到采集卡，先插好 HDMI 采集卡再点重新检测');
      return;
    }
    if (!nativeUvcOpen()) toast.error('打不开采集画面');
  };

  return (
    <div className="px-4 py-4 md:px-6 md:py-5">
      <div className="grid gap-5 lg:grid-cols-[minmax(0,380px)_minmax(0,1fr)]">
        <div className="space-y-4">
          <div className="rounded-md border border-border bg-card/40 p-4">
            <div className="flex items-center justify-between">
              <span className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
                USB 设备诊断
              </span>
              <span
                className={cn(
                  'rounded-sm border px-1.5 py-0.5 font-mono text-[10px]',
                  uvcCount > 0 ? 'border-success/40 bg-success/10 text-success' : 'border-border text-muted-foreground',
                )}
              >
                {uvcCount > 0 ? `${uvcCount} 个采集卡` : '未发现采集卡'}
              </span>
            </div>

            {!native && (
              <p className="mt-2 rounded-sm border border-border bg-background px-2.5 py-2 text-[11px] leading-relaxed text-muted-foreground">
                浏览器环境读不到手机 USB 口，请在 App 内打开本页查看真实设备列表。
              </p>
            )}

            <div className="mt-3 space-y-2">
              {devices.map((device) => {
                const result = diagnose(device);
                return (
                  <div key={device.name} className="rounded-sm border border-border bg-background p-3">
                    <div className="flex items-start gap-2">
                      <Usb className="mt-0.5 size-3.5 shrink-0 text-primary" />
                      <div className="min-w-0 flex-1">
                        <div className="truncate text-[12px] text-foreground">
                          {device.product || device.manufacturer || '未知 USB 设备'}
                        </div>
                        <div className="mt-0.5 font-mono text-[10px] text-muted-foreground">
                          {hex(device.vid)}:{hex(device.pid)} · 类 {device.cls}（{CLASS_NAME[device.cls] ?? '未知'}）·
                          <span className={device.perm ? 'text-success' : 'text-warning'}>
                            {device.perm ? 'USB 权限已授予' : 'USB 权限未授予'}
                          </span>
                          {' · '}
                          {device.interfaces.length} 个接口
                        </div>
                      </div>
                    </div>

                    <div
                      className={cn(
                        'mt-2 flex items-start gap-1.5 rounded-sm px-2 py-1.5 text-[10px] leading-relaxed',
                        result.tone === 'warn'
                          ? 'bg-warning/10 text-warning'
                          : result.tone === 'ok'
                            ? 'bg-success/10 text-success'
                            : 'bg-destructive/10 text-destructive',
                      )}
                    >
                      {result.tone === 'ok' ? (
                        <CheckCircle2 className="mt-0.5 size-3 shrink-0" />
                      ) : (
                        <AlertTriangle className="mt-0.5 size-3 shrink-0" />
                      )}
                      <span>
                        <b className="font-medium">{result.title}</b> · {result.detail}
                      </span>
                    </div>

                    <div className="mt-2 flex flex-wrap gap-1 font-mono text-[9px] text-muted-foreground">
                      <span className="rounded-sm border border-border px-1 py-0.5">
                        {device.iso ? 'ISO 等时' : device.bulk ? 'BULK' : '无数据端点'}
                      </span>
                      <span className="rounded-sm border border-border px-1 py-0.5">
                        视频接口 {device.videoInterfaces}
                      </span>
                      {device.interfaces.map((item) => (
                        <span key={item.id} className="rounded-sm border border-border px-1 py-0.5">
                          IF{item.id}·{item.cls}/{item.sub}·{item.endpoints}ep
                        </span>
                      ))}
                    </div>
                  </div>
                );
              })}

              {loaded && native && devices.length === 0 && (
                <div className="rounded-sm border border-dashed border-border px-3 py-3 text-[11px] leading-relaxed text-muted-foreground">
                  没有读到 USB 设备。排查顺序：① 用 OTG 转接头，手机要支持 USB Host；② 采集卡供电要足（HDMI
                  采集卡常需外接供电或带供电的 HUB）；③ 换一根支持数据传输的线；④ 系统「USB 配置」选「自动」。
                </div>
              )}
            </div>

            <Button type="button" variant="outline" size="sm" className="mt-3 h-8 w-full" onClick={refresh}>
              <RefreshCw className="size-3.5" />
              重新检测
            </Button>
          </div>
        </div>

        <div className="space-y-4">
          <div className="rounded-md border border-border bg-card/40 p-4">
            <div className="flex items-center gap-2">
              <MonitorPlay className="size-3.5 text-primary" />
              <span className="text-xs font-medium text-foreground">采集卡画面</span>
            </div>
            <p className="mt-2 text-[11px] leading-relaxed text-muted-foreground">
              把 NVR 的 HDMI 输出接到采集卡，插上手机，点下面按钮直接出画面。内置原生 UVC 驱动，优先协商
              1920×1080@30 的 MJPEG 流；采集卡不支持时自动降级到 1080p 其它格式或 720p30。
            </p>

            <Button type="button" className="mt-3 h-9 w-full" onClick={openCapture} disabled={uvcCount === 0}>
              <MonitorPlay className="size-3.5" />
              {uvcCount === 0 ? '先插入采集卡' : '打开采集画面'}
            </Button>

            <p className="mt-2 text-[10px] leading-relaxed text-muted-foreground">
              最稳的授权方式：插上采集卡时系统会问「用哪个应用打开此 USB
              设备」，选「安防工具箱」，权限自动给上，不用再点弹窗。若系统没有弹出这个询问，直接点「打开采集画面」，程序会自己申请并兜底轮询。退出画面后采集卡自动释放。
            </p>
          </div>

          <div className="grid gap-3 sm:grid-cols-2">
            <Tip
              icon={<Plug className="size-3.5 text-primary" />}
              title="必须走 OTG 主机模式"
              body="手机要能对外供电并识别 USB 设备；多数机型需要在系统设置里手动打开 OTG。采集卡功耗大时用带供电的 HUB。"
            />
            <Tip
              icon={<Zap className="size-3.5 text-primary" />}
              title="1080p30 需要 MJPEG"
              body="USB 2.0 带宽只够 YUY2 出 1080p5 左右，要 30 帧必须选支持 MJPEG 输出的采集卡（多数几十元的卡都支持）。"
            />
          </div>
        </div>
      </div>
    </div>
  );
}

function Tip({ icon, title, body }: { icon: ReactNode; title: string; body: string }) {
  return (
    <div className="rounded-md border border-border bg-card/30 p-3">
      <div className="flex items-center gap-2 text-[11px] font-medium text-foreground">
        {icon}
        {title}
      </div>
      <p className="mt-1.5 text-[11px] leading-relaxed text-muted-foreground">{body}</p>
    </div>
  );
}

function hex(value: number) {
  return `0x${value.toString(16).toUpperCase().padStart(4, '0')}`;
}
