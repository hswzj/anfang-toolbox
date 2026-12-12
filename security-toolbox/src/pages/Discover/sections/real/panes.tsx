import { useState, type ReactNode } from 'react';
import { Clock, Factory, Info, KeyRound, Loader2, Moon, Power, RotateCcw, Save, Sparkles, Sun, Timer } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import { Switch } from '@/components/ui/switch';
import { isValidIPv4 } from '@/lib/net';
import { cn } from '@/lib/utils';
import type { IOnvifInfo } from '@/lib/native';

const POSITIONS = [
  { value: 'UpperLeft', label: '左上' },
  { value: 'UpperRight', label: '右上' },
  { value: 'LowerLeft', label: '左下' },
  { value: 'LowerRight', label: '右下' },
];

const RESOLUTIONS = ['3840x2160', '2560x1440', '1920x1080', '1280x720', '704x576', '640x480'];

const LIGHT_MODES = [
  {
    value: 'irLight',
    label: '红外',
    desc: '只开红外灯，画面黑白，夜视清晰',
    icon: <Moon className="size-3.5" />,
  },
  {
    value: 'colorVuWhiteLight',
    label: '白光',
    desc: '白光灯常亮，夜里保持彩色',
    icon: <Sun className="size-3.5" />,
  },
  {
    value: 'eventIntelligence',
    label: '智能切换',
    desc: '平时红外，检测到人车自动转白光',
    icon: <Sparkles className="size-3.5" />,
  },
  {
    value: 'close',
    label: '关闭补光',
    desc: '不补光，纯环境光拍摄',
    icon: <Power className="size-3.5" />,
  },
];

/** ONVIF 兜底：只能表达红外滤光片的开/关/自动 */
const LIGHT_TO_IR_CUT: Record<string, string> = {
  irLight: 'ON',
  colorVuWhiteLight: 'OFF',
  eventIntelligence: 'AUTO',
  close: 'OFF',
};

export interface PaneProps {
  data: IOnvifInfo;
  busy: boolean;
  /** 下发通道：海康走 ISAPI（拿设备管理员账号直接写，稳定生效），其它走 ONVIF */
  via?: 'onvif' | 'isapi';
  onSave: (payload: Record<string, unknown>, patch: Partial<IOnvifInfo>) => void;
  /** 维护动作：重启 / 恢复出厂（会断流，不参与 patch 流程） */
  onCommand?: (what: 'reboot' | 'reset' | 'password', payload?: Record<string, unknown>) => void;
}

function Field({ label, children, hint }: { label: string; children: ReactNode; hint?: string }) {
  return (
    <div>
      <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
        {label}
      </label>
      {children}
      {hint && <p className="mt-1.5 text-[11px] leading-relaxed text-muted-foreground">{hint}</p>}
    </div>
  );
}

function SaveBar({
  busy,
  onClick,
  label,
  via = 'onvif',
  disabled = false,
}: {
  busy: boolean;
  onClick: () => void;
  label: string;
  via?: 'onvif' | 'isapi';
  disabled?: boolean;
}) {
  return (
    <div className="flex items-center justify-between gap-3 border-t border-border pt-4">
      <p className="flex-1 font-mono text-[11px] leading-relaxed text-muted-foreground">
        {via === 'isapi' ? '参数通过海康 ISAPI 直接下发，保存后立即生效' : '参数通过 ONVIF 直接下发到设备，保存后立即生效'}
      </p>
      <Button type="button" className="h-9 shrink-0" disabled={busy || disabled} onClick={onClick}>
        {busy ? <Loader2 className="size-3.5 animate-spin" /> : <Save className="size-3.5" />}
        {label}
      </Button>
    </div>
  );
}

export function Overview({ data }: { data: IOnvifInfo }) {
  const rows: Array<[string, string]> = [
    ['厂商', data.manufacturer || '—'],
    ['型号', data.model || '—'],
    ['固件版本', data.firmware || '—'],
    ['序列号', data.serial || '—'],
    ['硬件 ID', data.hardware || '—'],
    ['编码格式', encodingLabel(data.encoder.encoding)],
    ['云台支持', data.ptz?.supported ? '支持' : '不支持'],
  ];
  return (
    <div className="rounded-md border border-border">
      {rows.map(([label, value]) => (
        <div
          key={label}
          className="flex items-start justify-between gap-4 border-b border-border px-3 py-2.5 last:border-0"
        >
          <span className="shrink-0 font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
            {label}
          </span>
          <span className="min-w-0 break-all text-right font-mono text-[11px] text-foreground">{value}</span>
        </div>
      ))}
    </div>
  );
}

export function NetworkPane({ ip, data, busy, onSave }: PaneProps & { ip: string }) {
  const [address, setAddress] = useState(data.network.ip);
  const [prefix, setPrefix] = useState(data.network.prefix);
  const [gateway, setGateway] = useState(data.network.gateway);
  const [dhcp, setDhcp] = useState(data.network.dhcp);
  const [error, setError] = useState('');

  const save = () => {
    if (!dhcp) {
      if (!isValidIPv4(address)) {
        setError('IP 地址格式不正确');
        return;
      }
      if (!isValidIPv4(gateway)) {
        setError('网关格式不正确');
        return;
      }
      const length = Number(prefix);
      if (!Number.isFinite(length) || length < 8 || length > 32) {
        setError('掩码长度需在 8–32 之间');
        return;
      }
    }
    setError('');
    onSave(
      { ip: address, prefix: String(prefix), gateway, dhcp: String(dhcp) },
      { network: { ip: address, prefix: String(prefix), gateway, dhcp } },
    );
  };

  return (
    <div className="space-y-4">
      <div className="flex items-center justify-between rounded-md border border-border bg-card/50 px-3 py-2.5">
        <div>
          <p className="text-xs text-foreground">自动获取 IP（DHCP）</p>
          <p className="mt-0.5 text-[11px] text-muted-foreground">关闭后可手动填写静态地址</p>
        </div>
        <Switch checked={dhcp} onCheckedChange={setDhcp} />
      </div>

      <Field label="IP 地址">
        <Input
          value={address}
          disabled={dhcp}
          spellCheck={false}
          onChange={(event) => setAddress(event.target.value)}
          className="h-9 bg-background font-mono text-xs"
        />
      </Field>
      <Field label="子网掩码长度">
        <Input
          value={prefix}
          disabled={dhcp}
          spellCheck={false}
          onChange={(event) => setPrefix(event.target.value)}
          className="h-9 bg-background font-mono text-xs"
          placeholder="24"
        />
      </Field>
      <Field label="默认网关">
        <Input
          value={gateway}
          disabled={dhcp}
          spellCheck={false}
          onChange={(event) => setGateway(event.target.value)}
          className="h-9 bg-background font-mono text-xs"
        />
      </Field>

      {error && <p className="text-[11px] text-destructive">{error}</p>}

      <p className="flex items-start gap-1.5 rounded-sm border border-warning/30 bg-warning/5 px-2.5 py-2 text-[11px] leading-relaxed text-warning/90">
        <Info className="mt-0.5 size-3 shrink-0" />
        改 IP 后设备会重启网络服务，当前 {ip} 将失联约 10 秒，请记录新地址。
      </p>

      <SaveBar busy={busy} onClick={save} label="下发网络参数" />
    </div>
  );
}

export function EncoderPane({ data, busy, via, onSave }: PaneProps) {
  const [resolution, setResolution] = useState(`${data.encoder.width}x${data.encoder.height}`);
  const [fps, setFps] = useState(String(data.encoder.fps));
  const [bitrate, setBitrate] = useState(String(data.encoder.bitrate));
  const [encoding, setEncoding] = useState(/H\.?265|HEVC/i.test(data.encoder.encoding) ? 'H265' : 'H264');

  const options = RESOLUTIONS.includes(resolution) ? RESOLUTIONS : [resolution, ...RESOLUTIONS];

  const save = () => {
    const [width, height] = resolution.split('x').map((item) => Number(item));
    const rate = Number(bitrate);
    onSave(
      { width, height, fps: Number(fps), bitrate: rate, encoding },
      { encoder: { ...data.encoder, width, height, fps: Number(fps), bitrate: rate, encoding } },
    );
  };

  return (
    <div className="space-y-4">
      <Field
        label="编码格式"
        hint="老录像机 / 旧 NVR 常认不出 H.265，改回 H.264 就能正常出图；设备重建码流约 3–5 秒。"
      >
        <div className="grid grid-cols-2 gap-2">
          {[
            { value: 'H264', label: 'H.264', desc: '兼容性最好' },
            { value: 'H265', label: 'H.265', desc: '省带宽' },
          ].map((item) => {
            const active = encoding === item.value;
            return (
              <button
                key={item.value}
                type="button"
                onClick={() => setEncoding(item.value)}
                className={cn(
                  'rounded-md border px-3 py-2.5 text-left transition-colors',
                  active
                    ? 'border-primary/60 bg-primary/10 text-primary'
                    : 'border-border text-muted-foreground hover:text-foreground',
                )}
              >
                <span className="block text-xs font-medium">{item.label}</span>
                <span className="mt-0.5 block text-[10px] leading-snug opacity-80">{item.desc}</span>
              </button>
            );
          })}
        </div>
      </Field>

      <Field label="主码流分辨率" hint="部分机型只接受其能力集内的分辨率，下发失败会返回设备原因。">
        <Select value={resolution} onValueChange={setResolution}>
          <SelectTrigger className="h-9 bg-background font-mono text-xs">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {options.map((item) => (
              <SelectItem key={item} value={item}>
                {item}
              </SelectItem>
            ))}
          </SelectContent>
        </Select>
      </Field>

      <Field label="帧率 (fps)">
        <Select value={fps} onValueChange={setFps}>
          <SelectTrigger className="h-9 bg-background font-mono text-xs">
            <SelectValue />
          </SelectTrigger>
          <SelectContent>
            {['25', '20', '15', '12', '10', '5'].map((item) => (
              <SelectItem key={item} value={item}>
                {item} fps
              </SelectItem>
            ))}
          </SelectContent>
        </Select>
      </Field>

      <Field label="码率上限 (kbps)">
        <Input
          value={bitrate}
          spellCheck={false}
          onChange={(event) => setBitrate(event.target.value)}
          className="h-9 bg-background font-mono text-xs"
        />
      </Field>

      <SaveBar busy={busy} onClick={save} label="下发编码参数" via={via} />
    </div>
  );
}

export function LightPane({ data, busy, via, onSave }: PaneProps) {
  const light = data.light;
  const [mode, setMode] = useState(light?.mode || 'eventIntelligence');

  if (!light?.supported) {
    return (
      <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] leading-relaxed text-muted-foreground">
        该设备没有返回补光灯配置，无法切换红外/白光；可在设备 Web 后台的「图像 → 显示设置 → 日夜切换」里调整。
      </p>
    );
  }

  const available = (light.modes || '')
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean);
  const shown = LIGHT_MODES.filter((item) => available.length === 0 || available.includes(item.value));

  return (
    <div className="space-y-4">
      <div className="grid grid-cols-2 gap-2">
        {shown.map((item) => {
          const active = mode === item.value;
          return (
            <button
              key={item.value}
              type="button"
              onClick={() => setMode(item.value)}
              className={cn(
                'rounded-md border px-2 py-3 text-left transition-colors',
                active
                  ? 'border-primary/60 bg-primary/10 text-primary'
                  : 'border-border text-muted-foreground hover:text-foreground',
              )}
            >
              <span className="flex items-center gap-1.5 text-xs font-medium">
                {item.icon}
                {item.label}
              </span>
              <span className="mt-1 block text-[10px] leading-snug opacity-80">{item.desc}</span>
            </button>
          );
        })}
      </div>

      <p className="flex items-start gap-1.5 rounded-sm border border-border bg-card/50 px-2.5 py-2 text-[11px] leading-relaxed text-muted-foreground">
        <Info className="mt-0.5 size-3 shrink-0" />
        {via === 'isapi'
          ? '直接写设备的补光配置（ISAPI supplementLight），切换后画面约 1–3 秒完成日夜模式切换，可能短暂黑屏。'
          : '当前设备未走 ISAPI，只能下发 ONVIF 标准的红外滤光片（IrCut）开关；白光与智能切换需要设备支持 ISAPI。'}
      </p>

      <SaveBar
        busy={busy}
        via={via}
        label={`下发${LIGHT_MODES.find((item) => item.value === mode)?.label ?? '灯光'}模式`}
        onClick={() =>
          onSave(
            via === 'isapi'
              ? { mode }
              : { irCut: LIGHT_TO_IR_CUT[mode] ?? 'AUTO' },
            { light: { ...light, mode }, imaging: { irCut: LIGHT_TO_IR_CUT[mode] ?? 'AUTO' } },
          )
        }
      />
    </div>
  );
}

const SYNC_MODES = [
  { value: 'manual', label: '手动校准', desc: '点下发时用手机当前时间写进设备' },
  { value: 'NTP', label: '自动对时', desc: '设备自己定时向 NTP 服务器校时' },
];

function encodingLabel(raw: string) {
  const value = (raw || '').toUpperCase();
  if (value.includes('265') || value.includes('HEVC')) return 'H.265';
  if (value.includes('264') || value.includes('AVC')) return 'H.264';
  if (value.includes('JPEG') || value.includes('MJPEG')) return 'MJPEG';
  return raw || '—';
}

function uptimeText(seconds: number) {
  if (!seconds || seconds <= 0) return '—';
  const days = Math.floor(seconds / 86400);
  const hours = Math.floor((seconds % 86400) / 3600);
  const mins = Math.floor((seconds % 3600) / 60);
  if (days > 0) return `${days} 天 ${hours} 小时`;
  if (hours > 0) return `${hours} 小时 ${mins} 分`;
  return `${mins} 分`;
}

export function MaintPane({ data, busy, via, onSave, onCommand }: PaneProps) {
  const maint = data.maint;
  const [pick, setPick] = useState<string | null>(null);
  const deviceMode = maint?.timeMode === 'NTP' ? 'NTP' : 'manual';
  const mode = pick ?? deviceMode;
  const [rebootArmed, setRebootArmed] = useState(false);
  const [resetStep, setResetStep] = useState(0);

  if (!maint || maint.supported === false) {
    return (
      <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] leading-relaxed text-muted-foreground">
        这台设备没有返回时间服务（ONVIF GetSystemDateAndTime），对时与重启需要在设备自带网页里操作。
      </p>
    );
  }

  const canReset = via === 'isapi' || Boolean(data.users?.supported);
  // 海康走 ISAPI（/ISAPI/Security/users）能真正改密码；TP-Link / 水星这一代 ONVIF 只实现了 GetUsers
  const canManageUsers = via === 'isapi' || (Boolean(data.users?.supported) && data.users?.writable !== false);
  const userLocked = via !== 'isapi' && Boolean(data.users?.supported) && data.users?.writable === false;
  const userList = data.users?.list ?? [];
  const [userPick, setUserPick] = useState(userList[0]?.name ?? 'admin');
  const [newPass, setNewPass] = useState('');
  const [confirmPass, setConfirmPass] = useState('');
  const passReady = newPass.length >= 8 && newPass === confirmPass;

  const deviceTime = maint.localTime ? maint.localTime.replace('T', ' ').slice(0, 19) : '—';

  return (
    <div className="space-y-4">
      <div className="space-y-2 rounded-sm border border-border bg-card/40 px-3 py-2.5">
        <div className="flex items-center justify-between text-[11px]">
          <span className="text-muted-foreground">设备时间</span>
          <span className="font-mono text-foreground">{deviceTime}</span>
        </div>
        <div className="flex items-center justify-between text-[11px]">
          <span className="text-muted-foreground">已运行</span>
          <span className="font-mono text-foreground">
            {maint.uptime >= 0 ? uptimeText(maint.uptime) : '—'}
          </span>
        </div>
        <div className="flex items-center justify-between text-[11px]">
          <span className="text-muted-foreground">对时方式</span>
          <span className="font-mono text-foreground">
            {maint.timeMode === 'NTP' ? `NTP · ${maint.ntpServer || '设备默认服务器'}` : '手动'}
          </span>
        </div>
      </div>

      <div className="grid grid-cols-2 gap-2">
        {SYNC_MODES.map((item) => {
          const active = mode === item.value;
          return (
            <button
              key={item.value}
              type="button"
              onClick={() => setPick(item.value)}
              className={cn(
                'rounded-md border px-2 py-3 text-left transition-colors',
                active
                  ? 'border-primary/60 bg-primary/10 text-primary'
                  : 'border-border text-muted-foreground hover:text-foreground',
              )}
            >
              <span className="flex items-center gap-1.5 text-xs font-medium">
                {item.value === 'NTP' ? <Clock className="size-3.5" /> : <Timer className="size-3.5" />}
                {item.label}
              </span>
              <span className="mt-1 block text-[10px] leading-snug opacity-80">{item.desc}</span>
            </button>
          );
        })}
      </div>

      <SaveBar
        busy={busy}
        via={via}
        label={
          mode === deviceMode
            ? mode === 'NTP'
              ? '重新同步 NTP 配置'
              : '立即用手机时间对时'
            : mode === 'NTP'
              ? '切换为自动对时'
              : '切换为手动对时'
        }
        onClick={() =>
          onSave(
            mode === 'NTP'
              ? { mode: 'NTP', timeZone: maint.timeZone || 'CST-8:00:00' }
              : { mode: 'manual', timeZone: maint.timeZone || 'CST-8:00:00' },
            { maint: { ...maint, timeMode: mode } },
          )
        }
      />

      <div className="space-y-2 border-t border-border pt-3">
        <button
          type="button"
          disabled={busy}
          onClick={() => {
            if (!rebootArmed) {
              setRebootArmed(true);
              window.setTimeout(() => setRebootArmed(false), 6000);
              return;
            }
            setRebootArmed(false);
            onCommand?.('reboot');
          }}
          className={cn(
            'flex w-full items-center justify-between rounded-sm border px-3 py-2.5 text-[12px] transition-colors disabled:opacity-50',
            rebootArmed
              ? 'border-destructive/60 bg-destructive/10 text-destructive'
              : 'border-border text-foreground active:bg-accent',
          )}
        >
          <span className="flex items-center gap-2">
            <RotateCcw className="size-3.5" />
            {rebootArmed ? '再点一次确认重启' : '重新启动设备'}
          </span>
          <span className="font-mono text-[10px] text-muted-foreground">约 40 秒</span>
        </button>

        {canReset && (
        <button
          type="button"
          disabled={busy}
          onClick={() => {
            if (resetStep === 0) {
              setResetStep(1);
              window.setTimeout(() => setResetStep(0), 8000);
              return;
            }
            if (resetStep === 1) {
              setResetStep(2);
              return;
            }
            setResetStep(0);
            onCommand?.('reset', { mode: via === 'isapi' ? 'basic' : 'soft' });
          }}
          className={cn(
            'flex w-full items-center justify-between rounded-sm border px-3 py-2.5 text-[12px] transition-colors disabled:opacity-50',
            resetStep > 0
              ? 'border-destructive/60 bg-destructive/10 text-destructive'
              : 'border-border text-muted-foreground',
          )}
        >
          <span className="flex items-center gap-2">
            <Factory className="size-3.5" />
            {resetStep === 0 ? '恢复出厂设置' : resetStep === 1 ? '确认恢复出厂？（会清空参数）' : '最后确认：恢复后需重新配置'}
          </span>
          <span className="font-mono text-[10px] opacity-70">{resetStep === 0 ? '保留网络' : `${resetStep}/2`}</span>
        </button>
        )}

        <p className="flex items-start gap-1.5 text-[10px] leading-relaxed text-muted-foreground">
          <Info className="mt-0.5 size-3 shrink-0" />
          {canReset
            ? '恢复出厂会清空通道名、OSD、编码、账号等设置，IP 与网关保留；执行后设备重启，若密码被复位需要重新登录。'
            : '这台设备走 ONVIF 管理：支持对时与重启；恢复出厂需要设备的 ONVIF 账号达到管理员级，当前读不到用户列表，请在设备网页里操作。'}
        </p>
      </div>

      {canManageUsers && (
        <div className="space-y-3 border-t border-border pt-3">
          <p className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
            账号密码{via === 'isapi' ? ' · ISAPI' : ''}
          </p>
          <div className="grid grid-cols-2 gap-2">
            <Field label="账号">
              <Select value={userPick} onValueChange={setUserPick}>
                <SelectTrigger className="h-9 bg-background font-mono text-xs">
                  <SelectValue placeholder="admin" />
                </SelectTrigger>
                <SelectContent>
                  {(userList.length ? userList : [{ name: 'admin', level: 'Administrator' }]).map((item) => (
                    <SelectItem key={item.name} value={item.name} className="font-mono text-xs">
                      {item.name} · {item.level === 'Administrator' ? '管理员' : item.level || '普通'}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </Field>
            <Field label="新密码" hint={via === 'isapi' ? '8–16 位；改完应用会自动用新密码重连。' : '8–32 位；改完应用会自动用新密码重连。'}>
              <Input
                value={newPass}
                spellCheck={false}
                onChange={(event) => setNewPass(event.target.value)}
                className="h-9 bg-background font-mono text-xs"
              />
            </Field>
          </div>
          <Field label="确认新密码">
            <Input
              value={confirmPass}
              spellCheck={false}
              onChange={(event) => setConfirmPass(event.target.value)}
              className="h-9 bg-background font-mono text-xs"
            />
          </Field>
          <button
            type="button"
            disabled={busy || !passReady}
            onClick={() => onCommand?.('password', { user: userPick, password: newPass, level: 'Administrator' })}
            className={cn(
              'flex w-full items-center justify-between rounded-sm border px-3 py-2.5 text-[12px] transition-colors disabled:opacity-40',
              'border-border text-foreground active:bg-accent',
            )}
          >
            <span className="flex items-center gap-2">
              <KeyRound className="size-3.5" />
              修改设备密码
            </span>
            <span className="font-mono text-[10px] text-muted-foreground">
              {newPass.length === 0 ? '需 8 位以上' : newPass !== confirmPass ? '两次不一致' : newPass.length < 8 ? '太短' : via === 'isapi' ? 'ISAPI 直改' : 'ONVIF SetUser'}
            </span>
          </button>
        </div>
      )}

      {userLocked && (
        <p className="flex items-start gap-1.5 border-t border-border pt-3 text-[10px] leading-relaxed text-muted-foreground">
          <Info className="mt-0.5 size-3 shrink-0" />
          这台设备的固件没有实现 ONVIF 改密码（SetUser 直接返回 500），TP-Link / 水星这一代都是这样，
          改密码只能去设备自己的网页或官方 App 里改。
        </p>
      )}
    </div>
  );
}

export function OsdPane({ data, busy, via, onSave }: PaneProps) {
  const [text, setText] = useState(data.osd.text);
  const [position, setPosition] = useState(data.osd.position);

  if (!data.osd.supported) {
    return (
      <p className="rounded-sm border border-border bg-card/50 px-3 py-3 text-[11px] leading-relaxed text-muted-foreground">
        该设备没有返回 OSD 配置项，通常需要在设备 Web 后台的「图像 → OSD 设置」里修改。
      </p>
    );
  }

  return (
    <div className="space-y-4">
      <Field label="通道名称" hint={`当前字符数 ${text.length}，多数机型限制 16–32 字节。`}>
        <Input
          value={text}
          spellCheck={false}
          onChange={(event) => setText(event.target.value)}
          className="h-9 bg-background font-mono text-xs"
          placeholder="CAM-01"
        />
      </Field>

      <Field label="叠加位置">
        <div className="grid grid-cols-2 gap-2">
          {POSITIONS.map((item) => (
            <button
              key={item.value}
              type="button"
              onClick={() => setPosition(item.value)}
              className={cn(
                'rounded-sm border px-3 py-2 text-xs transition-colors',
                position === item.value
                  ? 'border-primary/60 bg-primary/10 text-primary'
                  : 'border-border text-muted-foreground hover:text-foreground',
              )}
            >
              {item.label}
            </button>
          ))}
        </div>
      </Field>

      <SaveBar
        busy={busy}
        onClick={() => onSave({ text, position }, { osd: { ...data.osd, text, position } })}
        label="下发 OSD 设置"
        via={via}
      />
    </div>
  );
}