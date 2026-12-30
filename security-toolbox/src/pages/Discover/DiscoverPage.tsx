import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { KeyRound, Network, ShieldCheck } from 'lucide-react';
import { toast } from 'sonner';
import { MOCK_SCAN_POOL, type ICamera } from '@/data/devices';
import { loadDevices, saveDevices } from '@/lib/persist';
import { toCamera } from '@/lib/deviceMap';
import { rangePrefix } from '@/lib/net';
import { hasNative, nativeScan, nativeStop, nativeSubnetPrefix, parseRawDevice, subscribeNative } from '@/lib/native';
import ScanPanel from '@/pages/Discover/sections/ScanPanel';
import DeviceTable from '@/pages/Discover/sections/DeviceTable';
import BatchDialog, { type BatchMode } from '@/pages/Discover/sections/BatchDialog';

const TICK = 620;
// 每次打开 App 只在首次进入设备发现页时自动扫描一次；切到其它页再回来不再重复扫描（仍需手动扫描时点按钮）。
// 放在模块级：页面卸载重挂不会重置，只有 WebView 页面重载（App 重新打开 / 进程重建）才会清零。
let autoScanDone = false;

export default function DiscoverPage() {
  const navigate = useNavigate();

  // 切回本页且未重新扫描时直接显示上次结果，不再自动扫一遍
  const [devices, setDevices] = useState<ICamera[]>(() => loadDevices());
  const [status, setStatus] = useState<'idle' | 'scanning' | 'done'>(() => (loadDevices().length > 0 ? 'done' : 'idle'));
  const [progress, setProgress] = useState(() => (loadDevices().length > 0 ? 100 : 0));
  const [nic, setNic] = useState('wlan0');
  // 默认扫描范围跟随手机当前联网网段，取不到时回退 192.168.1.x
  const [range, setRange] = useState(() => {
    const prefix = nativeSubnetPrefix() ?? '192.168.1';
    return `${prefix}.1 - ${prefix}.254`;
  });
  const [protocols, setProtocols] = useState<string[]>(['onvif', 'sadp', 'fingerprint']);
  const [onlyCamera, setOnlyCamera] = useState(true);
  // 多选：按设备 id 记录，用于批量激活 / 改 IP / 改密码
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [batchMode, setBatchMode] = useState<BatchMode | null>(null);
  const timerRef = useRef<number | null>(null);
  const native = hasNative();

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        window.clearInterval(timerRef.current);
      }
    };
  }, []);

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      // 批量激活成功后即时更新列表里的「未激活」标识，不必等重新扫描
      if (event.kind === 'batch' && event.batch?.action === 'activate' && event.batch.state === 'ok') {
        const ip = event.batch.ip;
        setDevices((prev) => {
          if (!prev.some((item) => item.ip === ip && !item.activated)) return prev;
          const list = prev.map((item) => (item.ip === ip ? { ...item, activated: true } : item));
          saveDevices(list);
          return list;
        });
        return;
      }

      if (event.task !== 'scan') return;

      if (event.kind === 'device') {
        const raw = parseRawDevice(event.text);
        if (!raw) return;
        setDevices((prev) => {
          if (prev.some((item) => item.ip === raw.ip)) return prev;
          const list = [...prev, toCamera(raw)];
          saveDevices(list);
          return list;
        });
        setProgress((prev) => Math.min(94, prev + 7));
        return;
      }

      if (event.kind === 'line' && event.tone === 'err') {
        toast.error(event.text);
        return;
      }

      if (event.kind === 'done') {
        setStatus('done');
        setProgress(100);
        setDevices((prev) => {
          saveDevices(prev);
          const cameras = prev.filter((item) => item.camera !== false).length;
          const others = prev.length - cameras;
          toast.success(
            cameras > 0
              ? `扫描完成，发现 ${cameras} 台摄像头${others > 0 ? `（已过滤 ${others} 台非摄像头设备）` : ''}`
              : prev.length > 0
                ? `未发现摄像头，${others} 台设备已标记为非摄像头`
                : '扫描完成，未发现响应设备',
          );
          return prev;
        });
      }
    });
  }, [native]);

  const stopTimer = () => {
    if (timerRef.current !== null) {
      window.clearInterval(timerRef.current);
      timerRef.current = null;
    }
  };

  const startScan = () => {
    if (status === 'scanning') return;
    if (protocols.length === 0) {
      toast.error('请至少启用一种发现协议');
      return;
    }

    stopTimer();
    setSelected(new Set());
    setStatus('scanning');
    setProgress(0);
    setDevices([]);
    saveDevices([]);

    if (native) {
      nativeScan(rangePrefix(range));
      return;
    }

    let index = 0;
    timerRef.current = window.setInterval(() => {
      index += 1;
      setProgress(Math.min(100, Math.round((index / MOCK_SCAN_POOL.length) * 94) + 6));
      setDevices(MOCK_SCAN_POOL.slice(0, index));

      if (index >= MOCK_SCAN_POOL.length) {
        stopTimer();
        setStatus('done');
        setProgress(100);
        saveDevices(MOCK_SCAN_POOL);
        toast.success(`扫描完成，在 ${range} 内发现 ${MOCK_SCAN_POOL.length} 台设备`);
      }
    }, TICK);
  };

  // 每次打开应用（进入设备发现页）仅自动扫描一次；之后切页回来保留上次结果，不重复扫描
  useEffect(() => {
    if (autoScanDone) return;
    autoScanDone = true;
    startScan();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const cancelScan = () => {
    stopTimer();
    if (native) nativeStop();
    setStatus(devices.length > 0 ? 'done' : 'idle');
    setProgress(devices.length > 0 ? 100 : 0);
    saveDevices(devices);
  };

  const toggleProtocol = (key: string) => {
    setProtocols((prev) => (prev.includes(key) ? prev.filter((item) => item !== key) : [...prev, key]));
  };

  /** 点击设备直接进实时预览，账号自动带入。 */
  const openDevice = (device: ICamera) => {
    const search = new URLSearchParams({
      ip: device.ip,
      name: device.model || device.ip,
      brand: device.brand,
    });
    navigate(`/live?${search.toString()}`);
  };

  const cameraDevices = devices.filter((item) => item.camera !== false);
  const otherCount = devices.length - cameraDevices.length;
  const visibleDevices = onlyCamera ? cameraDevices : devices;
  const warningCount = cameraDevices.filter((item) => item.status === 'warning').length;
  const selectableDevices = visibleDevices.filter((item) => item.camera !== false);
  const selectedDevices = devices.filter((item) => selected.has(item.id));

  const toggleSelect = (id: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const selectAllVisible = () => {
    setSelected(new Set(selectableDevices.map((item) => item.id)));
  };

  return (
    <div className="flex min-h-full flex-col">
      <ScanPanel
        nic={nic}
        onNicChange={setNic}
        range={range}
        onRangeChange={setRange}
        protocols={protocols}
        onToggleProtocol={toggleProtocol}
        status={status}
        progress={progress}
        found={devices.length}
        onStart={startScan}
        onCancel={cancelScan}
      />

      <div className="flex-1 px-4 py-4 md:px-6 md:py-5">
        <div className="mb-3 flex flex-wrap items-center justify-between gap-3 border-b border-border pb-3">
          <div className="flex items-center gap-3">
            <h2 className="shrink-0 text-sm font-medium text-foreground">搜索结果</h2>
            <span className="rounded-sm border border-border px-1.5 py-0.5 font-mono text-[10px] tabular-nums text-muted-foreground">
              {visibleDevices.length} 台
            </span>
            {warningCount > 0 && (
              <span className="rounded-sm border border-warning/40 bg-warning/10 px-1.5 py-0.5 font-mono text-[10px] text-warning">
                {warningCount} 台待处理
              </span>
            )}
          </div>
          <div className="flex items-center gap-1 rounded-sm border border-border p-0.5">
            <button
              type="button"
              onClick={() => setOnlyCamera(true)}
              className={`rounded-[3px] px-2 py-1 font-mono text-[10px] transition-colors ${
                onlyCamera ? 'bg-primary/15 text-primary' : 'text-muted-foreground'
              }`}
            >
              只看摄像头 {cameraDevices.length}
            </button>
            <button
              type="button"
              onClick={() => setOnlyCamera(false)}
              className={`rounded-[3px] px-2 py-1 font-mono text-[10px] transition-colors ${
                onlyCamera ? 'text-muted-foreground' : 'bg-accent text-foreground'
              }`}
            >
              全部设备 {devices.length}
            </button>
          </div>
        </div>

        <div className="mb-2 flex flex-wrap items-center gap-2 rounded-sm border border-border bg-card/40 px-2.5 py-2">
          <span className="font-mono text-[11px] text-muted-foreground">
            {selectedDevices.length > 0
              ? `已选 ${selectedDevices.length} 台`
              : '勾选设备可批量激活 / 改 IP / 改密码'}
          </span>
          <div className="ml-auto flex flex-wrap items-center gap-1.5">
            {selectedDevices.length === 0 ? (
              <button
                type="button"
                onClick={selectAllVisible}
                disabled={selectableDevices.length === 0}
                className="rounded-sm border border-border px-2 py-1 font-mono text-[10px] text-muted-foreground active:bg-accent disabled:opacity-40"
              >
                全选（{selectableDevices.length}）
              </button>
            ) : (
              <>
                <button
                  type="button"
                  onClick={() => setBatchMode('activate')}
                  className="flex items-center gap-1 rounded-sm border border-primary/50 bg-primary/10 px-2 py-1 font-mono text-[10px] text-primary active:opacity-80"
                >
                  <ShieldCheck className="size-3" />
                  批量激活
                </button>
                <button
                  type="button"
                  onClick={() => setBatchMode('ip')}
                  className="flex items-center gap-1 rounded-sm border border-primary/50 bg-primary/10 px-2 py-1 font-mono text-[10px] text-primary active:opacity-80"
                >
                  <Network className="size-3" />
                  批量改 IP
                </button>
                <button
                  type="button"
                  onClick={() => setBatchMode('password')}
                  className="flex items-center gap-1 rounded-sm border border-primary/50 bg-primary/10 px-2 py-1 font-mono text-[10px] text-primary active:opacity-80"
                >
                  <KeyRound className="size-3" />
                  批量改密码
                </button>
                <button
                  type="button"
                  onClick={() => setSelected(new Set())}
                  className="rounded-sm border border-border px-2 py-1 font-mono text-[10px] text-muted-foreground active:bg-accent"
                >
                  取消
                </button>
              </>
            )}
          </div>
        </div>

        {onlyCamera && otherCount > 0 && (
          <button
            type="button"
            onClick={() => setOnlyCamera(false)}
            className="mb-2 flex w-full items-center gap-2 rounded-sm border border-warning/30 bg-warning/[0.06] px-2.5 py-1.5 text-left font-mono text-[10px] text-warning active:bg-warning/10"
          >
            已过滤 {otherCount} 台非摄像头设备（路由器 / 打印机 / NAS 等开放 80 端口的终端）
            <span className="ml-auto shrink-0">查看</span>
          </button>
        )}
        <div className="rounded-md border border-border bg-card/30">
          <DeviceTable
            devices={visibleDevices}
            scanning={status === 'scanning'}
            onOpen={openDevice}
            filtered={onlyCamera && otherCount > 0}
            selected={selected}
            onToggleSelect={toggleSelect}
          />
        </div>
      </div>

      {batchMode && selectedDevices.length > 0 && (
        <BatchDialog mode={batchMode} devices={selectedDevices} onClose={() => setBatchMode(null)} />
      )}
    </div>
  );
}