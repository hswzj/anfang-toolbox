import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import {
  ArrowLeft,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Eye,
  EyeOff,
  KeyRound,
  Loader2,
  Minus,
  Plus,
  Power,
  RotateCcw,
  ShieldCheck,
  Terminal,
  TriangleAlert,
  Video,
  ZoomIn,
} from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import type { BrandKey } from '@/data/devices';
import { authCandidates, getIsapiAuth, getLastAuth, saveCred, setIsapiAuth, setLastAuth } from '@/lib/credentials';
import {
  hasNative,
  nativeOnvifConnect,
  nativeOnvifRefresh,
  nativeOnvifSet,
  nativePreviewMove,
  nativePreviewStart,
  nativePreviewStop,
  nativePtz,
  nativePtzStop,
  nativeRtspProbe,
  nativeIsapiAuth,
  nativeIsapiInfo,
  nativeIsapiSet,
  subscribeNative,
  type IIsapiData,
  type IOnvifInfo,
  type IPreviewState,
} from '@/lib/native';
import { cn } from '@/lib/utils';
import { EncoderPane, LightPane, MaintPane, NetworkPane, OsdPane, Overview } from '@/pages/Discover/sections/real/panes';

/** 各品牌常见取流路径，探测时按品牌优先级排序。 */
const COMMON_PATHS = [
  '/stream1',
  '/stream2',
  '/Streaming/Channels/101',
  '/Streaming/Channels/102',
  '/cam/realmonitor?channel=1&subtype=0',
  '/cam/realmonitor?channel=1&subtype=1',
  '/11',
  '/1/1',
  '/live/ch0',
  '/live/ch1',
  '/h264/ch1/main/av_stream',
  '/media/video1',
  '/onvif1',
];

const BRAND_PATHS: Partial<Record<BrandKey, string[]>> = {
  hikvision: ['/Streaming/Channels/101', '/Streaming/Channels/102'],
  dahua: ['/cam/realmonitor?channel=1&subtype=0', '/cam/realmonitor?channel=1&subtype=1'],
  tvt: ['/11', '/cam/realmonitor?channel=1&subtype=0'],
  xiongmai: ['/cam/realmonitor?channel=1&subtype=0', '/11'],
  tplink: ['/stream1', '/stream2', '/h264/ch1/main/av_stream'],
  mercury: ['/stream1', '/live/ch0', '/stream2'],
  uniview: ['/media/video1', '/media/video2'],
  tiandy: ['/1/1', '/1/2'],
};

function probePaths(brand: string): string[] {
  const preferred = BRAND_PATHS[brand as BrandKey] ?? [];
  return [...preferred, ...COMMON_PATHS.filter((item) => !preferred.includes(item))].slice(0, 12);
}

interface ICred {
  user: string;
  pass: string;
}

export default function LivePage() {
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const native = hasNative();

  const ip = params.get('ip') ?? '';
  const name = params.get('name') || ip || '摄像头';
  const brand = params.get('brand') ?? 'generic';
  // 海康默认走 RTSP 直连 + ISAPI：海康的 ONVIF 登录只认网页里单独建的 ONVIF 用户，
  // 设备管理员（admin）不走 ONVIF；其他软件能直接连就是用了 RTSP / 私有协议
  const hik = brand === 'hikvision';

  const lastAuth = useMemo(() => getLastAuth(ip), [ip]);
  const candidates = useMemo(() => authCandidates(ip, 6), [ip]);

  // 登录门：本机存过这台设备的账号就直接进画面，否则先要密码
  const [gate, setGate] = useState<'login' | 'live'>(() => (!native || lastAuth ? 'live' : 'login'));
  const [user, setUser] = useState(lastAuth?.user ?? 'admin');
  const [pass, setPass] = useState(lastAuth?.pass ?? '');
  const [showPass, setShowPass] = useState(false);
  const credRef = useRef<ICred | null>(lastAuth ? { user: lastAuth.user, pass: lastAuth.pass } : null);
  const [authBusy, setAuthBusy] = useState(false);
  const [authError, setAuthError] = useState('');
  const [phaseText, setPhaseText] = useState('正在登录设备…');

  const [info, setInfo] = useState<IOnvifInfo | null>(null);
  // 只有设备真的支持补光灯（海康 ISAPI 读到 supplementLightMode）才显示「灯光」页
  const lightSupported = Boolean(info?.light?.supported);
  // 维护页：海康走 ISAPI，其它设备走 ONVIF 的时间/重启服务
  const maintAvailable = Boolean(info?.maint) && info?.maint?.supported !== false;
  // 有些设备（如海康默认关掉 ONVIF）能出画面但读不到参数，标一下，别一直显示"正在读取"
  const [onvifOff, setOnvifOff] = useState(false);
  const [preview, setPreview] = useState<IPreviewState>(() =>
    native
      ? { state: 'connecting', message: '正在连接视频流…', width: 0, height: 0 }
      : { state: 'playing', message: '浏览器预览', width: 1920, height: 1080 },
  );
  const [pending, setPending] = useState<{ url: string; cred: ICred } | null>(null);
  const [logs, setLogs] = useState<string[]>([]);
  const [showLog, setShowLog] = useState(false);
  const [settingBusy, setSettingBusy] = useState(false);
  // 海康走 ISAPI：ONVIF 报的编码格式与设备实际不一致（实测设备 H.265、ONVIF 说 H264），且写操作常被权限拒
  const [isapiOk, setIsapiOk] = useState(false);
  const [version, setVersion] = useState(0);
  const [zoom, setZoom] = useState(0);

  const stageRef = useRef<HTMLDivElement | null>(null);

  // 进入画面时从顶部开始，别沿用到发现页的滚动位置
  useEffect(() => {
    if (gate !== 'live') return;
    window.scrollTo(0, 0);
  }, [gate]);
  const startedRef = useRef('');
  const retriedRef = useRef(false);
  // 探测报告"认证被拒"后，是否已改用播放器直连再试过一次
  const retriedAuthRef = useRef(false);
  // 海康直连被拒后是否已回退 ONVIF 登录（只试一次：兼容用户只填了 ONVIF 账号的情况）
  const hikFallbackRef = useRef<'idle' | 'trying' | 'done'>('idle');
  // 品牌路径直连的候选与当前下标（低端机扛不住多路并发探测，优先单连接直连）
  const attemptRef = useRef<{ paths: string[]; i: number } | null>(null);
  // 本次是不是用户手动点了登录（自动登录时不要弹"认证失败"）
  const explicitRef = useRef(false);
  const isapiTriedRef = useRef(false);
  // ISAPI 读参数失败后的自动重试（设备刚重启或刚切码流时 HTTP 服务会短暂不响应）
  const isapiRetryRef = useRef(0);
  const isapiTimerRef = useRef(0);
  const [isapiErr, setIsapiErr] = useState('');
  // 设备管理密码手输框（海康 ISAPI 与 ONVIF/取流账号是两套时用）
  const [adminPass, setAdminPass] = useState('');
  const [adminEye, setAdminEye] = useState(false);
  // ISAPI 命中的设备管理员密码（ONVIF 账号与取流账号常不是同一套）
  const isapiPassRef = useRef<string | null>(null);
  // 认证被拒时是否已换 ISAPI 密码重试过（只试一次，避免死循环）
  const credSwapRef = useRef(false);
  // 最近一次成功的码流地址 / 改参数后设备重建码流的自动重连窗口
  const lastUrlRef = useRef('');
  const goodUrlRef = useRef('');
  const recoverUntilRef = useRef(0);
  const recoverTriesRef = useRef(0);
  const pendingSetRef = useRef<{ what: string; payload: Record<string, unknown> } | null>(null);
  const pendingPatch = useRef<Partial<IOnvifInfo> | null>(null);
  const pendingPassRef = useRef<{ user: string; pass: string } | null>(null);
  // 重启/恢复出厂后延时自动重连（回调在定义 reconnect 之后挂载）
  const reconnectRef = useRef<(() => void) | null>(null);
  const needInfoRefreshRef = useRef(false);

  // ISAPI 候选：命中过的管理员密码优先，避免被 ONVIF 那套密码顶掉
  const isapiPass = () => isapiPassRef.current ?? getIsapiAuth(ip)?.pass ?? null;

  const otherPasses = (primary: string) => {
    const saved = isapiPass();
    const list = authCandidates(ip, 6).map((item) => item.pass);
    if (saved && saved !== primary) list.unshift(saved);
    return Array.from(new Set(list.filter((item) => item !== primary))).slice(0, 5);
  };

  const ptzSupported = info?.ptz?.supported === true;

  const pushLog = useCallback((line: string) => {
    const text = String(line ?? '').trim();
    if (!text) return;
    setLogs((prev) => {
      // 接收统计每秒刷一条，会把 ISAPI/ONVIF 的关键信息挤掉：连续的同类统计只保留最新一条
      const isStat = text.startsWith('接收中') || text.startsWith('已接收');
      const last = prev[prev.length - 1] ?? '';
      if (isStat && (last.startsWith('接收中') || last.startsWith('已接收'))) {
        return [...prev.slice(0, -1), text];
      }
      return [...prev.slice(-60), text];
    });
  }, []);

  const beginStream = useCallback((url: string, next: ICred) => {
    if (!native || !url) return;
    lastUrlRef.current = url;
    setPreview({ state: 'connecting', message: '正在连接视频流…', width: 0, height: 0 });
    setPending({ url, cred: next });
  }, [native]);

  const startProbe = useCallback(
    (next: ICred) => {
      setPhaseText('正在自动识别码流…');
      retriedRef.current = true;
      nativeRtspProbe(ip, 554, next.user, next.pass, probePaths(brand));
    },
    [brand, ip],
  );

  // 已知品牌直接按码流路径单连接取流：不发探测风暴，低端 IPC 不会被自己打饱和
  const beginDirect = useCallback(
    (next: ICred) => {
      const preferred = BRAND_PATHS[brand as BrandKey] ?? [];
      if (!preferred.length) {
        startProbe(next);
        return;
      }
      attemptRef.current = { paths: preferred, i: 0 };
      setPhaseText('正在连接视频流…');
      beginStream(`rtsp://${ip}:554${preferred[0]}`, next);
    },
    [beginStream, brand, ip, startProbe],
  );

  // ---------------------------------------------------------------- 事件
  useEffect(() => {
    return subscribeNative((event) => {
      if (event.kind === 'preview' && event.preview) {
        setPreview(event.preview);
        if (event.preview.state === 'playing') {
          if (lastUrlRef.current) goodUrlRef.current = lastUrlRef.current;
          recoverTriesRef.current = 0;
          // 设备刚重启/刚断线重连：等画面真的出来，再补一次参数回读，维护页时间才不是旧值
          if (needInfoRefreshRef.current) {
            needInfoRefreshRef.current = false;
            const who = credRef.current ?? { user: user.trim() || 'admin', pass };
            // 设备刚重启时 ONVIF 服务往往比 RTSP 起得晚，隔几秒重试几次
            [1500, 12000, 30000].forEach((delay) => {
              window.setTimeout(() => {
                if (isapiOk) {
                  nativeIsapiInfo(ip, who.user, isapiPassRef.current ?? who.pass, otherPasses(isapiPassRef.current ?? who.pass));
                } else {
                  nativeOnvifRefresh(ip, who.user, who.pass);
                }
              }, delay);
            });
          }
        }
        if (event.preview.state === 'error') {
          pushLog(event.preview.message);
          // 刚下发过编码/OSD：设备会重建码流，这里直接按原地址重连，不要弹登录门
          if (recoverUntilRef.current > Date.now() && goodUrlRef.current && recoverTriesRef.current < 5) {
            recoverTriesRef.current += 1;
            attemptRef.current = null;
            nativePreviewStop();
            startedRef.current = '';
            setPhaseText('设备正在重建码流，自动重连…');
            const who = credRef.current ?? { user: user.trim() || 'admin', pass };
            const url = goodUrlRef.current;
            window.setTimeout(() => beginStream(url, who), 1400);
            return;
          }
          const message = event.preview.message || '';
          const authDenied = /密码|认证|401|用户名|unauthorized/i.test(message);
          // 认证被拒和码流路径无关：别再去试下一条路径或探测十几条地址，
          // 每多试一次就多一次错误密码，容易把设备打到临时锁定
          if (!authDenied) {
            const attempt = attemptRef.current;
            if (attempt && attempt.i + 1 < attempt.paths.length) {
              attempt.i += 1;
              nativePreviewStop();
              startedRef.current = '';
              setPhaseText(`换一条码流地址再试…（${attempt.paths[attempt.i]}）`);
              beginStream(`rtsp://${ip}:554${attempt.paths[attempt.i]}`, credRef.current ?? { user: user.trim() || 'admin', pass });
              return;
            }
            // 直连这条地址没出画面，换常见路径再探一次
            if (!retriedRef.current) {
              retriedRef.current = true;
              nativePreviewStop();
              startedRef.current = '';
              startProbe(credRef.current ?? { user: user.trim() || 'admin', pass });
              setPhaseText('换一条码流地址再试…');
              return;
            }
          }
          // 真取不到流：只有认证被拒才退回登录门，其它原因留在画面上给提示
          if (authDenied) {
            // 海康直连（管理员账号）被拒：可能填的是 ONVIF 账号，回退 ONVIF 登录再试一次
            if (hik && hikFallbackRef.current === 'idle' && !credSwapRef.current) {
              hikFallbackRef.current = 'trying';
              attemptRef.current = null;
              nativePreviewStop();
              startedRef.current = '';
              const who = credRef.current ?? { user: user.trim() || 'admin', pass };
              setAuthBusy(true);
              setPhaseText('直连被拒，尝试 ONVIF 登录…');
              setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
              nativeOnvifConnect(ip, who.user, who.pass);
              return;
            }
            const alt = isapiPassRef.current;
            if (!credSwapRef.current && alt && alt !== (credRef.current?.pass ?? '')) {
              // ONVIF 账号与取流账号是两套密码：用 ISAPI 验证过的设备密码再试一次
              credSwapRef.current = true;
              retriedRef.current = false;
              attemptRef.current = null;
              nativePreviewStop();
              startedRef.current = '';
              const next = { user: credRef.current?.user || user.trim() || 'admin', pass: alt };
              credRef.current = next;
              saveCred(next.user, next.pass);
              setLastAuth(ip, next.user, next.pass);
              setPhaseText('换用设备管理员密码重试…');
              beginDirect(next);
              return;
            }
            attemptRef.current = null;
            nativePreviewStop();
            startedRef.current = '';
            setAuthBusy(false);
            setGate('login');
            setAuthError('设备拒绝认证：请确认密码；若已多次尝试，摄像头可能已临时锁定（约 30 分钟，断电重启可立即解除）');
            setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
          }
        }
        return;
      }
      if (event.kind === 'previewlog' && event.previewLog) {
        pushLog(event.previewLog);
        return;
      }
      if (event.kind === 'previewclose') {
        navigate(-1);
        return;
      }
      if (event.kind === 'onvif' && event.onvif) {
        const data = event.onvif;
        if (data.ip && data.ip !== ip) return;
        if (data.action === 'refresh') {
          if (data.ok && data.data) {
            setInfo((prev) => (prev && (prev as { via?: string }).via === 'isapi' ? prev : data.data));
          }
          return;
        }
        if (data.action === 'connect') {
          setAuthBusy(false);
          if (data.ok && data.data) {
            if (hik) hikFallbackRef.current = 'done';
            // ISAPI 读到过就不要再被 ONVIF 的数据覆盖（ONVIF 报的编码/灯光都不准）
            setInfo((prev) => (prev && (prev as { via?: string }).via === 'isapi' ? prev : data.data));
            setAuthError('');
            const who = credRef.current ?? { user: user.trim() || 'admin', pass };
            credRef.current = who;
            saveCred(who.user, who.pass);
            setLastAuth(ip, who.user, who.pass);
            setGate('live');
            if (data.data.streamUri) {
              attemptRef.current = null;
              setPhaseText('已登录，正在打开画面…');
              beginStream(data.data.streamUri, who);
            } else {
              beginDirect(who);
            }
            return;
          }
          const failure = data.message || '登录失败';
          // 海康：正常流程走 RTSP 直连；只有直连被拒才回退到这里试一次 ONVIF。
          // 回退也失败说明 RTSP 与 ONVIF 都不认这套账号，直接回登录门，别再打其它请求
          if (hik && hikFallbackRef.current === 'trying') {
            hikFallbackRef.current = 'done';
            nativePreviewStop();
            startedRef.current = '';
            attemptRef.current = null;
            setGate('login');
            setAuthError(
              /密码|认证|401|用户名|unauthorized/i.test(failure)
                ? '设备拒绝认证：请确认密码；若已多次尝试，摄像头可能已临时锁定（约 30 分钟，断电重启可立即解除）'
                : failure,
            );
            setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
            return;
          }
          setPhaseText(failure);
          const networkDown = /超时|拒绝|不可达|无响应|timeout|refused|connect/i.test(failure);
          // ONVIF 被关掉（海康很常见，回 404 "ONVIF integrate function is disabled"）
          // 不是密码错，直接降级成 RTSP 直连，别把用户挡在登录门里
          const onvifDisabled = /404|未开启|未返回标准|not found|disabled|不支持/i.test(failure);
          if (onvifDisabled) setOnvifOff(true);
          const authFail = /密码|认证|401|用户名|unauthorized/i.test(failure);
          if (authFail && explicitRef.current) {
            // 用户手动登录、且设备明确说账号不对，才退回登录门
            nativePreviewStop();
            startedRef.current = '';
            setGate('login');
            setAuthError(failure);
            setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
          } else {
            // 其它情况（ONVIF 未开 / 端口不通 / 自动登录）都不打扰用户，直接单连接取流
            setGate('live');
            setPhaseText(onvifDisabled ? '设备未开启 ONVIF，改用 RTSP 直连…' : networkDown ? 'ONVIF 端口未响应，改用 RTSP 直连…' : '正在连接视频流…');
            beginDirect(credRef.current ?? { user: user.trim() || 'admin', pass });
          }
          return;
        }
        if (data.action === 'password') {
          setSettingBusy(false);
          pendingSetRef.current = null;
          pendingPatch.current = null;
          if (!data.ok) {
            toast.error(data.message || '改密码失败');
            return;
          }
          toast.success(data.message || '密码已修改');
          const nextPass = String(pendingPassRef.current?.pass ?? '');
          const nextUser = String(pendingPassRef.current?.user ?? (user.trim() || 'admin'));
          if (nextPass) {
            const who = { user: nextUser, pass: nextPass };
            credRef.current = who;
            saveCred(who.user, who.pass);
            setLastAuth(ip, who.user, who.pass);
            setIsapiAuth(ip, who.user, who.pass);
          }
          pendingPassRef.current = null;
          window.setTimeout(() => nativeOnvifRefresh(ip, nextUser, nextPass), 1200);
          return;
        }
        if (data.action === 'set') {
          const doing = pendingSetRef.current?.what ?? '';
          setSettingBusy(false);
          if (!data.ok) {
            pendingSetRef.current = null;
            pendingPatch.current = null;
            toast.error(data.message || '下发失败');
            return;
          }
          toast.success(data.message || '参数已下发');
          recoverUntilRef.current = Date.now() + 20000;
          const patch = pendingPatch.current;
          pendingPatch.current = null;
          pendingSetRef.current = null;
          setVersion((prev) => prev + 1);
          if (patch) setInfo((prev) => (prev ? { ...prev, ...patch } : prev));
          if (doing === 'reboot') {
            nativePreviewStop();
            startedRef.current = '';
            attemptRef.current = null;
            needInfoRefreshRef.current = true;
            setPhaseText('设备重启中，约 40 秒后自动重连…');
            setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
            window.setTimeout(() => reconnectRef.current?.(), 45000);
            return;
          }
          // 对时/编码这类改动，回读一次让界面显示设备真实值
          const who = credRef.current ?? { user: user.trim() || 'admin', pass };
          window.setTimeout(() => nativeOnvifConnect(ip, who.user, who.pass), 1500);
        }
        return;
      }
      if (event.kind === 'isapi' && event.isapi) {
        const result = event.isapi;
        if (result.ip && result.ip !== ip) return;
        if (result.action === 'info') {
          pushLog('ISAPI：' + (result.message || ''));
          if (!result.ok || !result.data) {
            // 设备刚上电/刚切码流时 ISAPI 会短暂不响应：自动再试几次，别让功能设置一直停在“正在读取”
            setIsapiErr(result.message || '没读到设备参数');
            if (isapiRetryRef.current < 3) {
              isapiRetryRef.current += 1;
              const who = credRef.current ?? { user: user.trim() || 'admin', pass };
              const effective = isapiPass() ?? who.pass;
              window.clearTimeout(isapiTimerRef.current);
              isapiTimerRef.current = window.setTimeout(() => {
                nativeIsapiInfo(ip, who.user, effective, otherPasses(effective));
              }, 1500 * isapiRetryRef.current);
            }
            return;
          }
          let real: IIsapiData;
          try {
            real = (typeof result.data === 'string'
              ? (JSON.parse(result.data) as IIsapiData)
              : result.data) as IIsapiData;
          } catch (error) {
            const text = error instanceof Error ? error.message : String(error);
            window.AndroidBridge?.jsError('live.isapi.parse', text);
            setIsapiErr(`设备参数解析失败：${text}`);
            return;
          }
          if (result.pass) {
            isapiPassRef.current = result.pass;
            // 记下来：下次进预览直接用这套管理员密码，不再被 ONVIF 密码覆盖
            setIsapiAuth(ip, (credRef.current?.user ?? (user.trim() || 'admin')), result.pass);
          }
          isapiRetryRef.current = 0;
          setIsapiErr('');
          setIsapiOk(true);
          setOnvifOff(false);
          setInfo((prev) => ({
            manufacturer: real.manufacturer || prev?.manufacturer || '',
            model: real.model || prev?.model || '',
            firmware: real.firmware || prev?.firmware || '',
            serial: real.serial || prev?.serial || '',
            hardware: prev?.hardware ?? '',
            profileToken: prev?.profileToken ?? '',
            mediaUrl: prev?.mediaUrl ?? '',
            imagingUrl: prev?.imagingUrl ?? '',
            network: prev?.network ?? { ip, prefix: '', gateway: '', dhcp: false },
            encoder: real.encoder,
            osd: { text: real.osd.text, position: real.osd.position, supported: real.osd.supported },
            imaging: prev?.imaging ?? { irCut: '' },
            light: real.light ?? prev?.light,
            maint: real.maint ?? prev?.maint,
            streamUri: prev?.streamUri,
            ptz: prev?.ptz ?? { supported: false, zoom: false, token: '' },
          }));
          return;
        }
        // action === 'set'
        const doing = pendingSetRef.current?.what ?? '';
        setSettingBusy(false);
        if (result.ok) {
          if (result.pass) isapiPassRef.current = result.pass;
          recoverUntilRef.current = Date.now() + 20000;
          toast.success(result.message || '已下发');
          const patch = pendingPatch.current;
          pendingPatch.current = null;
          pendingSetRef.current = null;
          setVersion((prev) => prev + 1);
          if (patch) setInfo((prev) => (prev ? { ...prev, ...patch } : prev));
          if (doing === 'reboot' || doing === 'reset') {
            // 设备立刻断网重启：停流、提示，等它起来再自动重连
            nativePreviewStop();
            startedRef.current = '';
            attemptRef.current = null;
            needInfoRefreshRef.current = true;
            const wait = doing === 'reset' ? 75000 : 45000;
            setPhaseText(doing === 'reset' ? '设备恢复出厂并重启中，约 1 分钟后自动重连…' : '设备重启中，约 40 秒后自动重连…');
            setPreview({ state: 'connecting', message: '', width: 0, height: 0 });
            window.setTimeout(() => reconnectRef.current?.(), wait);
            return;
          }
          // 设备可能把关联参数一起重置（切编码会把码率打回默认），回读一次以设备为准
          const whoNow = credRef.current ?? { user: user.trim() || 'admin', pass };
          const passNow = isapiPassRef.current ?? whoNow.pass;
          window.setTimeout(() => {
            if (isapiOk) {
              nativeIsapiInfo(ip, whoNow.user, passNow, otherPasses(passNow));
            } else {
              nativeOnvifConnect(ip, whoNow.user, whoNow.pass);
            }
          }, 2500);
          return;
        }
        const retry = pendingSetRef.current;
        const denied = /权限|密码|认证|403|401/.test(result.message || '');
        if (retry && denied) {
          // ISAPI 账号不是设备管理员：退回 ONVIF 再试一次，失败信息由 ONVIF 那边给出
          pendingSetRef.current = null;
          setIsapiOk(false);
          setSettingBusy(true);
          nativeOnvifSet(ip, retry.what, retry.payload);
          return;
        }
        pendingSetRef.current = null;
        pendingPatch.current = null;
        toast.error(result.message || '下发失败');
        return;
      }
      if (event.kind === 'probe' && event.probe) {
        if (event.probe.ip && event.probe.ip !== ip) return;
        if (event.probe.ok) {
          attemptRef.current = null;
          setPhaseText('已识别码流，正在打开画面…');
          beginStream(event.probe.url, credRef.current ?? { user: user.trim() || 'admin', pass });
        } else if (event.probe.needsAuth && event.probe.url && !retriedAuthRef.current) {
          // 探测阶段的 Digest 可能和设备要求不一致（海康常见），别急着报密码错：
          // 先用这条路径真播一次，播放器的认证流程更完整，能通就直接出画面
          retriedAuthRef.current = true;
          retriedRef.current = true;
          attemptRef.current = null;
          setPhaseText('路径存在，正在直接尝试取流…');
          beginStream(event.probe.url, credRef.current ?? { user: user.trim() || 'admin', pass });
        } else {
          setPreview({ state: 'error', message: event.probe.message || '没有连上视频流', width: 0, height: 0 });
          setPhaseText(event.probe.message || '没有连上视频流');
        }
      }
    });
  }, [beginDirect, beginStream, hik, ip, navigate, pass, pushLog, startProbe, user]);

  // 本机存过账号：静默登录，直接进画面
  useEffect(() => {
    if (!native || !ip || !lastAuth) return;
    const timer = window.setTimeout(() => {
      if (hik) {
        // 海康：不经过 ONVIF，直接用管理员账号走 RTSP 直连（和 iVMS / VLC 一样）
        setPhaseText('正在直连视频流…');
        retriedRef.current = false;
        retriedAuthRef.current = false;
        attemptRef.current = null;
        hikFallbackRef.current = 'idle';
        beginDirect(lastAuth);
        return;
      }
      setAuthBusy(true);
      nativeOnvifConnect(ip, lastAuth.user, lastAuth.pass);
    }, 60);
    return () => window.clearTimeout(timer);
  }, [beginDirect, hik, native, ip, lastAuth]);

  // 拿到码流地址后，按画面实际位置启动原生叠层
  useEffect(() => {
    if (!native || !pending) return;
    const timer = window.setTimeout(() => {
      const node = stageRef.current;
      if (!node) return;
      const rect = node.getBoundingClientRect();
      startedRef.current = pending.url;
      nativePreviewStart(pending.url, pending.cred.user, pending.cred.pass, {
        x: rect.left,
        y: rect.top,
        w: rect.width,
        h: rect.height,
      });
      setPending(null);
    }, 120);
    return () => window.clearTimeout(timer);
  }, [native, pending]);

  // 海康：出画面后用 ISAPI 读设备的真实编码/通道名（ONVIF 的编码字段不可信）
  useEffect(() => {
    if (!native || gate !== 'live') return;
    if (brand !== 'hikvision' || isapiTriedRef.current) return;
    if (preview.state !== 'playing') return;
    isapiTriedRef.current = true;
    const who = credRef.current ?? { user: user.trim() || 'admin', pass };
    nativeIsapiInfo(ip, who.user, who.pass, otherPasses(who.pass));
  }, [brand, gate, ip, native, pass, preview.state, user]);

  // 兜底：进画面 8 秒后若还没读到参数，主动读一次（有的机器预览状态回调不全）
  useEffect(() => {
    if (!native || gate !== 'live' || brand !== 'hikvision') return;
    const timer = window.setTimeout(() => {
      if (isapiOk || isapiTriedRef.current) return;
      isapiTriedRef.current = true;
      const who = credRef.current ?? { user: user.trim() || 'admin', pass };
      nativeIsapiInfo(ip, who.user, who.pass, otherPasses(who.pass));
    }, 8000);
    return () => window.clearTimeout(timer);
  }, [brand, gate, ip, isapiOk, native, pass, user]);

  // 屏幕旋转 / 尺寸变化时，原生叠层跟着挪
  useEffect(() => {
    const sync = () => {
      const node = stageRef.current;
      if (!node || !startedRef.current) return;
      const rect = node.getBoundingClientRect();
      nativePreviewMove({ x: rect.left, y: rect.top, w: rect.width, h: rect.height });
    };
    window.addEventListener('resize', sync);
    window.addEventListener('orientationchange', sync);
    return () => {
      window.removeEventListener('resize', sync);
      window.removeEventListener('orientationchange', sync);
    };
  }, []);

  useEffect(() => {
    return () => {
      nativePreviewStop();
      startedRef.current = '';
    };
  }, []);

  // ---------------------------------------------------------------- 操作
  const submitLogin = () => {
    const next = { user: user.trim() || 'admin', pass };
    credRef.current = next;
    // 手动输入的账号一定留在密码库里：ONVIF 可能用另一套账号密码连上，别把它冲掉
    if (next.pass) saveCred(next.user, next.pass);
    setAuthError('');
    setGate('live');
    setPhaseText('正在登录设备…');
    setPreview({ state: 'connecting', message: '正在连接视频流…', width: 0, height: 0 });
    retriedRef.current = false;
    retriedAuthRef.current = false;
    attemptRef.current = null;
    explicitRef.current = true;
    hikFallbackRef.current = 'idle';
    if (hik) {
      // 海康：不先走 ONVIF（海康 ONVIF 只认单独创建的 ONVIF 用户），直接用管理员账号取流
      setAuthBusy(false);
      setPhaseText('正在直连视频流…');
      beginDirect(next);
      return;
    }
    setAuthBusy(true);
    nativeOnvifConnect(ip, next.user, next.pass);
  };

  const reconnect = () => {
    nativePreviewStop();
    startedRef.current = '';
    // 重连时重读一次 ISAPI 参数（设备可能刚重启完）
    isapiTriedRef.current = false;
    isapiRetryRef.current = 0;
    setIsapiErr('');
    hikFallbackRef.current = 'idle';
    const next = credRef.current ?? { user: user.trim() || 'admin', pass };
    setPreview({ state: 'connecting', message: '重新连接…', width: 0, height: 0 });
    setPhaseText('正在重新连接…');
    if (info?.streamUri) {
      beginStream(info.streamUri, next);
    } else {
      beginDirect(next);
    }
  };

  useEffect(() => {
    reconnectRef.current = reconnect;
  });

  const backToLogin = () => {
    nativePreviewStop();
    startedRef.current = '';
    setGate('login');
    setAuthError('换个密码再试');
  };

  const exit = () => {
    nativePreviewStop();
    navigate(-1);
  };

  const move = (pan: number, tilt: number) => {
    if (!ptzSupported) return;
    nativePtz(ip, pan, tilt, 0);
  };

  const stopMove = () => {
    if (!ptzSupported) return;
    nativePtzStop(ip);
  };

  const zoomTo = (delta: number) => {
    const next = Math.max(-100, Math.min(100, zoom + delta));
    setZoom(next);
    nativePtz(ip, 0, 0, delta);
    window.setTimeout(() => nativePtzStop(ip), 260);
  };

  const apply = (
    what: 'network' | 'encoder' | 'osd' | 'light' | 'time' | 'imaging',
    payload: Record<string, unknown>,
    patch: Partial<IOnvifInfo>,
  ) => {
    pendingPatch.current = patch;
    setSettingBusy(true);
    if (isapiOk && (what === 'encoder' || what === 'osd' || what === 'light' || what === 'time')) {
      const who = credRef.current ?? { user: user.trim() || 'admin', pass };
      const effective = isapiPass() ?? who.pass;
      pendingSetRef.current = { what, payload };
      nativeIsapiSet(ip, who.user, effective, what, payload, otherPasses(effective));
      return;
    }
    nativeOnvifSet(ip, what, payload);
  };

  const statusTone =
    preview.state === 'playing' ? 'text-success' : preview.state === 'error' ? 'text-destructive' : 'text-warning';
  const statusText =
    preview.state === 'playing' ? '直播中' : preview.state === 'error' ? '未出画面' : authBusy ? '登录中' : '连接中';

  // ---------------------------------------------------------------- 登录门
  if (gate === 'login') {
    return (
      <div className="flex h-screen flex-col overflow-hidden bg-background">
        <div className="flex items-center gap-2 border-b border-border px-3 py-2.5">
          <button type="button" onClick={() => navigate(-1)} className="text-muted-foreground">
            <ArrowLeft className="size-5" />
          </button>
          <div className="min-w-0 flex-1">
            <div className="truncate text-[13px] font-medium text-foreground">{name}</div>
            <div className="truncate font-mono text-[10px] text-muted-foreground">{ip}</div>
          </div>
        </div>

        <div className="flex-1 overflow-y-auto px-5 pb-6">
          <div className="pt-8">
            <div className="grid size-12 place-items-center rounded-lg border border-primary/30 bg-primary/10">
              <ShieldCheck className="size-6 text-primary" />
            </div>
            <h1 className="mt-4 text-lg font-semibold leading-tight text-foreground">登录摄像头</h1>
            <p className="mt-1.5 text-xs leading-relaxed text-muted-foreground">
              输入设备的登录密码，登录后直接进入实时画面。
            </p>
          </div>

          <div className="mt-6 space-y-3">
            <div>
              <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
                用户名
              </label>
              <Input
                value={user}
                spellCheck={false}
                autoCapitalize="none"
                onChange={(event) => setUser(event.target.value)}
                className="h-11 bg-card font-mono text-sm"
                placeholder="admin"
              />
            </div>

            <div>
              <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
                密码
              </label>
              <div className="relative">
                <Input
                  type={showPass ? 'text' : 'password'}
                  value={pass}
                  onChange={(event) => setPass(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter') submitLogin();
                  }}
                  className="h-11 bg-card pr-10 font-mono text-sm"
                  placeholder="设备登录密码"
                />
                <button
                  type="button"
                  aria-label={showPass ? '隐藏密码' : '显示密码'}
                  onClick={() => setShowPass((prev) => !prev)}
                  className="absolute right-1 top-1 grid size-9 place-items-center text-muted-foreground"
                >
                  {showPass ? <EyeOff className="size-4" /> : <Eye className="size-4" />}
                </button>
              </div>
            </div>

            {candidates.length > 0 && (
              <div>
                <div className="mb-1.5 flex items-center justify-between">
                  <span className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
                    常用密码
                  </span>
                  <span className="font-mono text-[10px] text-muted-foreground">点按即填入</span>
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {candidates.map((item, index) => (
                    <button
                      key={`${item.user}-${item.pass}-${index}`}
                      type="button"
                      onClick={() => {
                        setUser(item.user);
                        setPass(item.pass);
                      }}
                      className="max-w-full rounded-sm border border-primary/40 bg-primary/10 px-2 py-1 text-left font-mono text-[10px] text-primary active:opacity-80"
                    >
                      <span className="break-all">{item.label || item.pass || '空密码'}</span>
                    </button>
                  ))}
                </div>
              </div>
            )}

            {authError && (
              <div className="flex items-start gap-2 rounded-sm border border-destructive/40 bg-destructive/10 px-2.5 py-2">
                <TriangleAlert className="mt-0.5 size-3.5 shrink-0 text-destructive" />
                <p className="text-[11px] leading-relaxed text-destructive">{authError}</p>
              </div>
            )}

            <Button
              type="button"
              className="h-11 w-full"
              disabled={authBusy || user.trim().length === 0}
              onClick={submitLogin}
            >
              {authBusy ? <Loader2 className="size-4 animate-spin" /> : <Video className="size-4" />}
              {authBusy ? '正在登录…' : '登录并查看画面'}
            </Button>

            <p className="flex items-center justify-center gap-1.5 pt-1 font-mono text-[10px] text-muted-foreground">
              <KeyRound className="size-3" />
              密码只保存在本机，不会上传
            </p>
          </div>

          {logs.length > 0 && (
            <div className="mt-6">
              <button
                type="button"
                onClick={() => setShowLog((prev) => !prev)}
                className="flex w-full items-center justify-between rounded-sm border border-border px-2.5 py-2 text-[11px] text-muted-foreground"
              >
                <span className="flex items-center gap-1.5">
                  <Terminal className="size-3.5" />
                  连接日志
                </span>
                <ChevronDown className={cn('size-3.5 transition-transform', showLog && 'rotate-180')} />
              </button>
              {showLog && (
                <pre className="mt-2 max-h-40 overflow-y-auto rounded-sm border border-border bg-card/60 p-2 font-mono text-[10px] leading-relaxed text-muted-foreground">
                  {logs.join('\n')}
                </pre>
              )}
            </div>
          )}
        </div>
      </div>
    );
  }

  // ---------------------------------------------------------------- 预览
  return (
    <div className="flex h-screen flex-col overflow-hidden bg-background">
      <div className="flex items-center gap-2 border-b border-border px-3 py-2.5">
        <button type="button" onClick={exit} className="text-muted-foreground">
          <ArrowLeft className="size-5" />
        </button>
        <div className="min-w-0 flex-1">
          <div className="truncate text-[13px] font-medium text-foreground">{name}</div>
          <div className="truncate font-mono text-[10px] text-muted-foreground">
            {info ? `${info.manufacturer} ${info.model}`.trim() || ip : ip}
          </div>
        </div>
        <span className={cn('flex items-center gap-1 font-mono text-[10px]', statusTone)}>
          <span
            className={cn(
              'size-1.5 rounded-full',
              preview.state === 'playing' ? 'bg-success' : preview.state === 'error' ? 'bg-destructive' : 'bg-warning',
            )}
          />
          {statusText}
        </span>
      </div>

      {/* 视频区：手机端由原生 TextureView 叠在这块区域上，网页只负责占位 */}
      <div className="relative w-full shrink-0" style={{ aspectRatio: '16 / 9', background: '#000' }}>
        <div ref={stageRef} className="absolute inset-0" />
        {!native && (
          <img src="/images/preview-1.jpg" alt="" className="absolute inset-0 size-full object-cover opacity-90" />
        )}
        {preview.state === 'playing' && preview.width > 0 && (
          <div className="pointer-events-none absolute left-2 top-2 rounded-sm bg-black/45 px-1.5 py-0.5 font-mono text-[10px] text-white/70">
            {preview.width}×{preview.height}
          </div>
        )}
      </div>

      <div className="flex-1 overflow-y-auto px-4 pb-6 pt-3">
        {preview.state !== 'playing' && (
          <div className="mb-3 rounded-md border border-border bg-card/50 px-3 py-2.5">
            <div className="flex items-start gap-2">
              {preview.state === 'error' ? (
                <TriangleAlert className="mt-0.5 size-4 shrink-0 text-destructive" />
              ) : (
                <Loader2 className="mt-0.5 size-4 shrink-0 animate-spin text-primary" />
              )}
              <div className="min-w-0 flex-1">
                <p
                  className={cn(
                    'text-[11px] leading-relaxed',
                    preview.state === 'error' ? 'text-destructive' : 'text-muted-foreground',
                  )}
                >
                  {preview.state === 'error' ? preview.message || phaseText || '没有出画面' : phaseText}
                </p>
                {preview.state === 'error' && (
                  <div className="mt-2 flex gap-2">
                    <button
                      type="button"
                      className="rounded-sm border border-border px-2.5 py-1 font-mono text-[10px] text-foreground active:bg-accent"
                      onClick={reconnect}
                    >
                      再试一次
                    </button>
                    <button
                      type="button"
                      className="rounded-sm border border-primary/50 bg-primary/10 px-2.5 py-1 font-mono text-[10px] text-primary active:bg-primary/20"
                      onClick={backToLogin}
                    >
                      换密码登录
                    </button>
                  </div>
                )}
              </div>
            </div>
          </div>
        )}

        {/* 云台：仅在设备真的支持时才出现 */}
        {ptzSupported && (
          <div className="rounded-md border border-border bg-card/40 p-3">
            <div className="mb-2 flex items-center justify-between">
              <span className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">云台控制</span>
              <span className="font-mono text-[10px] text-muted-foreground">长按持续转动</span>
            </div>
            <div className="flex items-center justify-between gap-3">
              <div className="grid grid-cols-3 gap-1.5">
                <span />
                <PadButton label="上" onPress={() => move(0, 60)} onRelease={stopMove}>
                  <ChevronUp className="size-4" />
                </PadButton>
                <span />
                <PadButton label="左" onPress={() => move(-60, 0)} onRelease={stopMove}>
                  <ChevronLeft className="size-4" />
                </PadButton>
                <PadButton label="停" onPress={stopMove} onRelease={() => undefined}>
                  <RotateCcw className="size-4" />
                </PadButton>
                <PadButton label="右" onPress={() => move(60, 0)} onRelease={stopMove}>
                  <ChevronRight className="size-4" />
                </PadButton>
                <span />
                <PadButton label="下" onPress={() => move(0, -60)} onRelease={stopMove}>
                  <ChevronDown className="size-4" />
                </PadButton>
                <span />
              </div>

              <div className="flex flex-1 flex-col items-center gap-2">
                <div className="flex w-full items-center gap-2">
                  <button
                    type="button"
                    aria-label="缩小"
                    className="grid size-9 shrink-0 place-items-center rounded-sm border border-border text-foreground active:bg-accent"
                    onClick={() => zoomTo(-40)}
                  >
                    <Minus className="size-4" />
                  </button>
                  <div className="flex-1 text-center">
                    <div className="font-mono text-[10px] text-muted-foreground">变倍</div>
                    <div className="font-mono text-sm text-foreground">{zoom > 0 ? `+${zoom}` : zoom}</div>
                  </div>
                  <button
                    type="button"
                    aria-label="放大"
                    className="grid size-9 shrink-0 place-items-center rounded-sm border border-border text-foreground active:bg-accent"
                    onClick={() => zoomTo(40)}
                  >
                    <Plus className="size-4" />
                  </button>
                </div>
                <div className="flex items-center gap-1 font-mono text-[10px] text-muted-foreground">
                  <ZoomIn className="size-3" />
                  变倍后会自动停止
                </div>
              </div>
            </div>
          </div>
        )}

        {/* 摄像头功能设置 */}
        <div className={cn('rounded-md border border-border bg-card/30 p-3', ptzSupported && 'mt-3')}>
          <div className="mb-2 flex items-center justify-between">
            <span className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">功能设置</span>
            {settingBusy && (
              <span className="flex items-center gap-1 font-mono text-[10px] text-primary">
                <Loader2 className="size-3 animate-spin" />
                下发中
              </span>
            )}
          </div>


          {!isapiOk && isapiErr && (
            <div className="mb-2 rounded-sm border border-destructive/40 bg-destructive/5 p-2.5 text-[11px] leading-relaxed text-muted-foreground">
                    <p className="text-destructive">{isapiErr}</p>
                    <p className="mt-1">
                      海康这类设备的管理密码常和 ONVIF 账号不同（ONVIF 用户权限低，读不到编码/OSD）。填一次设备管理员密码，之后自动记住。
                    </p>
                    <div className="mt-2 flex items-center gap-2">
                      <div className="relative flex-1">
                        <Input
                          type={adminEye ? 'text' : 'password'}
                          value={adminPass}
                          onChange={(event) => setAdminPass(event.target.value)}
                          placeholder="设备管理员密码（如 admin 的密码）"
                          autoComplete="off"
                          className="h-8 pr-9 text-[12px]"
                        />
                        <button
                          type="button"
                          onClick={() => setAdminEye((prev) => !prev)}
                          className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground"
                        >
                          {adminEye ? <EyeOff className="size-3.5" /> : <Eye className="size-3.5" />}
                        </button>
                      </div>
                    </div>
                    <div className="mt-2 flex items-center gap-2">
                      <Button
                        type="button"
                        size="sm"
                        className="h-8"
                        onClick={() => {
                          const typed = adminPass.trim();
                          const who = credRef.current ?? { user: user.trim() || 'admin', pass };
                          isapiRetryRef.current = 0;
                          setIsapiErr('');
                          if (!typed) {
                            const effective = isapiPass() ?? who.pass;
                            nativeIsapiInfo(ip, who.user, effective, otherPasses(effective));
                            return;
                          }
                          isapiPassRef.current = typed;
                          setIsapiAuth(ip, who.user || 'admin', typed);
                          nativeIsapiAuth(ip, typed);
                          nativeIsapiInfo(ip, who.user || 'admin', typed, otherPasses(typed));
                        }}
                      >
                        <RotateCcw className="size-3" />
                        {adminPass.trim() ? '用这个密码读取' : '重新读取参数'}
                      </Button>
                    </div>
            </div>
          )}


          {info ? (
            <Tabs defaultValue="overview" className="flex-1">
              <TabsList className="w-full justify-start gap-1 overflow-x-auto bg-transparent p-0">
                <TabsTrigger value="overview" className="shrink-0 text-xs data-[state=active]:bg-accent">
                  设备
                </TabsTrigger>
                <TabsTrigger value="encoder" className="shrink-0 text-xs data-[state=active]:bg-accent">
                  编码
                </TabsTrigger>
                {(!isapiOk || Boolean(info.network?.prefix || info.network?.gateway)) && (
                  <TabsTrigger value="network" className="shrink-0 text-xs data-[state=active]:bg-accent">
                    网络
                  </TabsTrigger>
                )}
                {lightSupported && (
                  <TabsTrigger value="light" className="shrink-0 text-xs data-[state=active]:bg-accent">
                    灯光
                  </TabsTrigger>
                )}
                <TabsTrigger value="osd" className="shrink-0 text-xs data-[state=active]:bg-accent">
                  OSD
                </TabsTrigger>
                {maintAvailable && (
                  <TabsTrigger value="maint" className="shrink-0 text-xs data-[state=active]:bg-accent">
                    维护
                  </TabsTrigger>
                )}
              </TabsList>

              <TabsContent value="overview" className="mt-3">
                <Overview data={info} />
              </TabsContent>
              <TabsContent value="encoder" className="mt-3">
                <EncoderPane
                  key={`enc-${version}`}
                  data={info}
                  busy={settingBusy}
                  via={isapiOk ? 'isapi' : 'onvif'}
                  onSave={(payload, patch) => apply('encoder', payload, patch)}
                />
              </TabsContent>
              <TabsContent value="network" className="mt-3">
                <NetworkPane
                  key={`net-${version}`}
                  ip={ip}
                  data={info}
                  busy={settingBusy}
                  onSave={(payload, patch) => apply('network', payload, patch)}
                />
              </TabsContent>
              <TabsContent value="light" className="mt-3">
                <LightPane
                  key={`light-${version}`}
                  data={info}
                  busy={settingBusy}
                  via={isapiOk ? 'isapi' : 'onvif'}
                  onSave={(payload, patch) => apply(payload.mode ? 'light' : 'imaging', payload, patch)}
                />
              </TabsContent>
              <TabsContent value="osd" className="mt-3">
                <OsdPane
                  key={`osd-${version}`}
                  data={info}
                  busy={settingBusy}
                  via={isapiOk ? 'isapi' : 'onvif'}
                  onSave={(payload, patch) => apply('osd', payload, patch)}
                />
              </TabsContent>
              <TabsContent value="maint" className="mt-3">
                <MaintPane
                  key={`maint-${version}`}
                  data={info}
                  busy={settingBusy}
                  via={isapiOk ? 'isapi' : 'onvif'}
                  onSave={(payload, patch) => apply('time', payload, patch)}
                  onCommand={(what, payload) => {
                    setSettingBusy(true);
                    pendingPatch.current = null;
                    if (what === 'password') {
                      pendingPassRef.current = {
                        user: String(payload?.user ?? 'admin'),
                        pass: String(payload?.password ?? ''),
                      };
                    }
                    pendingSetRef.current = { what, payload: payload ?? {} };
                    if (!isapiOk) {
                      nativeOnvifSet(ip, what === 'reset' ? 'factory' : what, payload ?? {});
                      return;
                    }
                    const who = credRef.current ?? { user: user.trim() || 'admin', pass };
                    const effective = isapiPass() ?? who.pass;
                    nativeIsapiSet(ip, who.user, effective, what, payload ?? {}, otherPasses(effective));
                  }}
                />
              </TabsContent>
            </Tabs>
          ) : (
            <div className="px-1 py-2 text-[11px] leading-relaxed text-muted-foreground">
              {isapiErr ? (
                hik
                  ? '参数读取失败：海康设备会直接用管理员账号经 RTSP / ISAPI 连接，不需要新建 ONVIF 用户；请确认上方输入的是设备管理员密码后重试。'
                  : '这次没读到设备的参数，可先重试画面；画面出来后再点重连即可读取设置项。'
              ) : onvifOff ? (
                '该设备未开启 ONVIF，画面不受影响，但编码、网络、灯光、OSD、维护需在设备网页里修改（可在设备网页开启 ONVIF 后再回来看）。'
              ) : preview.state === 'error' ? (
                '这次没读到设备的参数，可先重试画面；画面出来后再点重连即可读取设置项。'
              ) : (
                '正在读取设备参数，稍候即可调整编码、网络、灯光、OSD 与维护。'
              )}
            </div>
          )}
        </div>

        {logs.length > 0 && (
          <div className="mt-3">
            <button
              type="button"
              onClick={() => setShowLog((prev) => !prev)}
              className="flex w-full items-center justify-between rounded-sm border border-border px-2.5 py-2 text-[11px] text-muted-foreground"
            >
              <span className="flex items-center gap-1.5">
                <Terminal className="size-3.5" />
                连接日志
              </span>
              <ChevronDown className={cn('size-3.5 transition-transform', showLog && 'rotate-180')} />
            </button>
            {showLog && (
              <pre className="mt-2 max-h-44 overflow-y-auto rounded-sm border border-border bg-card/60 p-2 font-mono text-[10px] leading-relaxed text-muted-foreground">
                {logs.join('\n')}
              </pre>
            )}
          </div>
        )}

        <div className="mt-3 grid grid-cols-2 gap-2">
          <Button type="button" variant="outline" className="h-9" onClick={reconnect}>
            <RotateCcw className="size-3.5" />
            重连画面
          </Button>
          <Button type="button" variant="outline" className="h-9" onClick={exit}>
            <Power className="size-3.5" />
            退出预览
          </Button>
        </div>
      </div>
    </div>
  );
}

function PadButton({
  label,
  children,
  onPress,
  onRelease,
}: {
  label: string;
  children: ReactNode;
  onPress: () => void;
  onRelease: () => void;
}) {
  return (
    <button
      type="button"
      aria-label={label}
      onPointerDown={(event) => {
        event.preventDefault();
        onPress();
      }}
      onPointerUp={onRelease}
      onPointerLeave={onRelease}
      onPointerCancel={onRelease}
      className="grid size-11 place-items-center rounded-sm border border-border bg-background text-foreground active:bg-primary/20 active:text-primary"
    >
      {children}
    </button>
  );
}