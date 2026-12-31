import { useEffect, useState } from 'react';
import { NavLink, Outlet, useLocation } from 'react-router-dom';
import { KeyRound, Moon, Radar, ShieldCheck, Sun, Usb, Wrench } from 'lucide-react';
import { Toaster } from 'sonner';
import { cn } from '@/lib/utils';
import LiveTimestamp from '@/components/LiveTimestamp';
import UpdateChecker from '@/components/UpdateChecker';
import { hasNative } from '@/lib/native';
import { getTheme, setTheme, subscribeTheme, type ThemeMode } from '@/lib/theme';

const IS_NATIVE = hasNative();
const LOCAL_IP =
  IS_NATIVE && typeof window !== 'undefined' && window.AndroidBridge
    ? window.AndroidBridge.localIp() || '—'
    : '192.168.1.24';
const NIC_LABEL = IS_NATIVE ? 'wlan0' : 'eth0';
const APP_VERSION =
  IS_NATIVE && typeof window !== 'undefined' && window.AndroidBridge
    ? window.AndroidBridge.version() || '1.15.0'
    : '1.15.0';

const NAV = [
  { path: '/', label: '设备发现', code: 'DISCOVERY', icon: Radar, desc: '局域网 ONVIF 摄像机搜索' },
  { path: '/tools', label: '网络工具', code: 'NET TOOLS', icon: Wrench, desc: 'Ping / IP 扫描 / Tracert' },
  { path: '/capture', label: 'USB 采集', code: 'CAPTURE', icon: Usb, desc: 'USB 采集卡查看 NVR 画面' },
  { path: '/creds', label: '密码库', code: 'CREDENTIALS', icon: KeyRound, desc: '常用摄像头账号管理' },
];

export const Layout = () => {
  const { pathname } = useLocation();
  const current =
    NAV.find((item) => (item.path === '/' ? pathname === '/' : pathname.startsWith(item.path))) ?? NAV[0];
  const [theme, setThemeState] = useState<ThemeMode>(getTheme);

  useEffect(() => subscribeTheme(() => setThemeState(getTheme())), []);

  const toggleTheme = () => setTheme(theme === 'light' ? 'dark' : 'light');

  return (
    <div className="flex h-screen overflow-hidden bg-background text-foreground">
      <aside className="hidden w-[230px] shrink-0 flex-col border-r border-sidebar-border bg-sidebar md:flex">
        <div className="flex h-16 items-center gap-3 border-b border-sidebar-border px-5">
          <div className="grid size-9 place-items-center rounded-md bg-primary text-primary-foreground">
            <ShieldCheck className="size-5" strokeWidth={2.2} />
          </div>
          <div>
            <div className="text-[15px] font-semibold leading-none tracking-tight">安防工具箱</div>
            <div className="mt-1 font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
              Security Kit {APP_VERSION}
            </div>
          </div>
        </div>

        <nav className="space-y-1 p-3">
          {NAV.map((item) => {
            const Icon = item.icon;
            return (
              <NavLink
                key={item.path}
                to={item.path}
                end={item.path === '/'}
                className={({ isActive }) =>
                  cn(
                    'group flex items-center gap-3 rounded-md px-3 py-2.5 text-sm transition-colors',
                    isActive
                      ? 'bg-sidebar-accent text-sidebar-accent-foreground'
                      : 'text-sidebar-foreground/70 hover:bg-sidebar-accent/60 hover:text-sidebar-foreground',
                  )
                }
              >
                {({ isActive }) => (
                  <>
                    <Icon className={cn('size-4 shrink-0', isActive ? 'text-primary' : 'text-muted-foreground')} />
                    <span className="flex-1">{item.label}</span>
                    <span
                      className={cn(
                        'size-1.5 rounded-full transition-opacity',
                        isActive ? 'bg-primary' : 'bg-transparent',
                      )}
                    />
                  </>
                )}
              </NavLink>
            );
          })}
        </nav>

        <div className="mt-auto space-y-3 p-3">
          <div className="rounded-md border border-border bg-card/70 p-3">
            <div className="flex items-center justify-between">
              <span className="font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">本机网卡</span>
              <span className="flex items-center gap-1.5 text-[10px] text-success">
                <span className="size-1.5 rounded-full bg-success" />
                在线
              </span>
            </div>
            <div className="mt-2 font-mono text-xs text-foreground">
              {NIC_LABEL} · {LOCAL_IP}/24
            </div>
            <div className="mt-1 font-mono text-[11px] text-muted-foreground">
              {IS_NATIVE ? '组播探测已就绪' : '网关 192.168.1.1'}
            </div>
          </div>
          <div className="px-1 text-[10px] leading-relaxed text-muted-foreground">
            {IS_NATIVE ? '实机模式 · 组播探测 + 端口扫描' : '演示环境 · 设备与扫描结果为内置样例'}
          </div>
        </div>
      </aside>

      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-14 shrink-0 items-center justify-between border-b border-border px-4 md:h-16 md:px-6">
          <div className="flex min-w-0 items-center gap-2.5">
            <div className="grid size-7 shrink-0 place-items-center rounded bg-primary text-primary-foreground md:hidden">
              <ShieldCheck className="size-4" strokeWidth={2.2} />
            </div>
            <div className="min-w-0">
              <h1 className="truncate text-[15px] font-semibold tracking-tight">{current.label}</h1>
              <p className="mt-0.5 truncate font-mono text-[11px] uppercase tracking-[0.14em] text-muted-foreground">
                {current.code} · {current.desc}
              </p>
            </div>
          </div>
          <div className="flex shrink-0 items-center gap-2 md:gap-4">
            <span
              className={
                IS_NATIVE
                  ? 'inline-flex items-center gap-1.5 rounded-sm border border-success/40 bg-success/10 px-2 py-1 font-mono text-[10px] uppercase tracking-widest text-success'
                  : 'inline-flex items-center gap-1.5 rounded-sm border border-warning/40 bg-warning/10 px-2 py-1 font-mono text-[10px] uppercase tracking-widest text-warning'
              }
            >
              {IS_NATIVE ? '实机' : '演示'}
            </span>
            <UpdateChecker />
            <button
              type="button"
              onClick={toggleTheme}
              aria-label={theme === 'light' ? '切换到暗色主题' : '切换到亮色主题'}
              title={theme === 'light' ? '切换到暗色主题' : '切换到亮色主题'}
              className="grid size-8 shrink-0 place-items-center rounded-md border border-border bg-card text-muted-foreground transition-colors hover:border-primary/50 hover:text-primary active:scale-95"
            >
              {theme === 'light' ? <Sun className="size-4" /> : <Moon className="size-4" />}
            </button>
            <LiveTimestamp className="hidden font-mono text-xs tabular-nums text-muted-foreground lg:block" />
          </div>
        </header>

        <main className="min-w-0 flex-1 overflow-y-auto pb-[68px] md:pb-0">
          <Outlet />
        </main>
      </div>

      <nav className="fixed inset-x-0 bottom-0 z-40 flex h-[68px] items-stretch border-t border-border bg-sidebar md:hidden">
        {NAV.map((item) => {
          const Icon = item.icon;
          return (
            <NavLink
              key={item.path}
              to={item.path}
              end={item.path === '/'}
              className={({ isActive }) =>
                cn(
                  'flex flex-1 flex-col items-center justify-center gap-1 text-[10px] transition-colors',
                  isActive ? 'text-primary' : 'text-muted-foreground',
                )
              }
            >
              {({ isActive }) => (
                <>
                  <Icon className="size-5" strokeWidth={isActive ? 2.2 : 1.8} />
                  <span>{item.label}</span>
                </>
              )}
            </NavLink>
          );
        })}
      </nav>

      <Toaster theme={theme} position="top-center" />
    </div>
  );
};
