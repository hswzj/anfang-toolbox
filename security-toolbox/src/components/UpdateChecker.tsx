import { useEffect, useRef, useState } from 'react';
import { CheckCircle2, Download, ExternalLink, RefreshCw, Settings2, X } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import {
  hasNative,
  nativeAutoCheckUpdate,
  nativeCheckUpdate,
  nativeDownloadUpdate,
  nativeGetUpdateSource,
  nativeInstallUpdate,
  nativeOpenUrl,
  nativeSetUpdateSource,
  subscribeNative,
  type IUpdateInfo,
} from '@/lib/native';
import { cn } from '@/lib/utils';

const RELEASES_URL = 'https://github.com/hswzj/anfang-toolbox/releases';
const DEFAULT_SOURCE = 'http://wzj423.wicp.net:8088/version.json';

function hostOf(url: string | undefined): string {
  if (!url) return '';
  try {
    return new URL(url).host;
  } catch {
    return url.replace(/^https?:\/\//, '').split('/')[0];
  }
}

export default function UpdateChecker() {
  const [open, setOpen] = useState(false);
  const [info, setInfo] = useState<IUpdateInfo | null>(null);
  const [source, setSource] = useState('');
  const [editing, setEditing] = useState(false);
  const [sourceInput, setSourceInput] = useState('');
  const notifiedRef = useRef(false);
  const openRef = useRef(false);
  const native = hasNative();
  openRef.current = open;

  useEffect(() => {
    if (!native) return;
    setSource(nativeGetUpdateSource() || DEFAULT_SOURCE);
    const unsubscribe = subscribeNative((event) => {
      if (event.kind !== 'update' || !event.update) return;
      const next = event.update;
      setInfo(next);
      if (next.state === 'available' && !notifiedRef.current && !openRef.current) {
        notifiedRef.current = true;
        toast(`发现新版本 ${next.latestVersion}`, {
          action: { label: '去更新', onClick: () => setOpen(true) },
        });
      }
      if (next.state === 'error') toast.error(next.message || '更新失败');
    });
    // 冷启动检查一次（原生侧 10 分钟节流）
    nativeAutoCheckUpdate();
    return unsubscribe;
  }, [native]);

  const checking = info?.state === 'checking';
  const downloading = info?.state === 'downloading';
  const available = info?.state === 'available' || info?.state === 'downloaded';
  const hasUpdate = Boolean(info && (info.state === 'available' || info.state === 'downloaded'));
  const shownSource = info?.source || hostOf(info?.sourceUrl) || hostOf(source) || 'wzj423.wicp.net:8088';
  const shownSourceUrl = source || info?.sourceUrl || DEFAULT_SOURCE;

  const openDialog = () => {
    if (native) setSource(nativeGetUpdateSource() || DEFAULT_SOURCE);
    setOpen(true);
  };

  const check = () => {
    if (!native) return;
    notifiedRef.current = true;
    setInfo({ action: 'check', state: 'checking', message: '正在检查更新…' });
    nativeCheckUpdate();
  };

  const download = () => {
    if (!native) return;
    setInfo((prev) => ({
      ...prev,
      action: 'download',
      state: 'downloading',
      progress: 0,
      message: '正在准备下载…',
    }));
    nativeDownloadUpdate();
  };

  const install = () => {
    if (!native) return;
    nativeInstallUpdate();
  };

  const startEdit = () => {
    setSourceInput(source === DEFAULT_SOURCE ? '' : source);
    setEditing(true);
  };

  const saveSource = () => {
    if (!native) return;
    const value = sourceInput.trim();
    setEditing(false);
    notifiedRef.current = true;
    setSource(value || DEFAULT_SOURCE);
    setInfo({ action: 'check', state: 'checking', message: '正在切换更新源…' });
    nativeSetUpdateSource(value);
  };

  const openReleases = () => {
    if (native) nativeOpenUrl(RELEASES_URL);
    else window.open(RELEASES_URL, '_blank', 'noopener,noreferrer');
  };

  return (
    <>
      <button
        type="button"
        onClick={openDialog}
        aria-label="在线更新"
        title="在线更新"
        className="relative grid size-8 shrink-0 place-items-center rounded-md border border-border bg-card text-muted-foreground transition-colors hover:border-primary/50 hover:text-primary active:scale-95"
      >
        <Download className="size-4" />
        {hasUpdate && (
          <span className="absolute -right-0.5 -top-0.5 size-2 rounded-full bg-primary ring-2 ring-background" />
        )}
      </button>

      {open && (
        <div
          className="fixed inset-0 z-50 grid place-items-center bg-black/60 p-4"
          onClick={() => setOpen(false)}
        >
          <div
            className="w-full max-w-md rounded-lg border border-border bg-card p-5 text-foreground shadow-2xl"
            onClick={(event) => event.stopPropagation()}
          >
            <div className="flex items-center justify-between gap-3">
              <div className="min-w-0">
                <h2 className="text-sm font-semibold">在线更新</h2>
                <p className="mt-0.5 truncate font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">
                  个人源 · {shownSource} · 失败回退 GITHUB
                </p>
              </div>
              <button
                type="button"
                onClick={() => setOpen(false)}
                aria-label="关闭"
                className="grid size-7 shrink-0 place-items-center rounded-md text-muted-foreground active:bg-accent"
              >
                <X className="size-4" />
              </button>
            </div>

            <div className="mt-4 space-y-2 rounded-md border border-border bg-background/60 p-3 font-mono text-[11px]">
              <div className="flex items-center justify-between">
                <span className="text-muted-foreground">当前版本</span>
                <span>{info?.currentVersion || '1.13.0'}</span>
              </div>
              <div className="flex items-center justify-between">
                <span className="text-muted-foreground">最新版本</span>
                <span className={cn(hasUpdate ? 'text-primary font-semibold' : '')}>
                  {info?.latestVersion || (native ? '检查中…' : '—')}
                </span>
              </div>
              <div className="flex items-center justify-between gap-3">
                <span className="shrink-0 text-muted-foreground">更新源</span>
                <span className="truncate text-right">{shownSource}</span>
              </div>
              {info?.apkName && (
                <div className="flex items-center justify-between gap-3 text-muted-foreground">
                  <span className="shrink-0">安装包</span>
                  <span className="truncate text-right">
                    {info.apkName}
                    {info.apkSize ? ` (${(info.apkSize / 1024 / 1024).toFixed(2)} MB)` : ''}
                  </span>
                </div>
              )}
            </div>

            {editing ? (
              <div className="mt-2 space-y-2 rounded-md border border-border bg-background/60 p-3">
                <p className="font-mono text-[10px] text-muted-foreground">
                  更新源地址（version.json 完整地址，留空恢复默认）
                </p>
                <input
                  value={sourceInput}
                  onChange={(event) => setSourceInput(event.target.value)}
                  placeholder={DEFAULT_SOURCE}
                  spellCheck={false}
                  autoCapitalize="off"
                  autoCorrect="off"
                  className="w-full rounded border border-border bg-card px-2 py-1.5 font-mono text-[11px] text-foreground outline-none placeholder:text-muted-foreground/60 focus:border-primary"
                />
                <div className="flex gap-2">
                  <Button type="button" size="sm" className="h-7 px-3 text-xs" onClick={saveSource}>
                    保存并检查
                  </Button>
                  <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    className="h-7 px-2 text-xs text-muted-foreground"
                    onClick={() => setEditing(false)}
                  >
                    取消
                  </Button>
                </div>
              </div>
            ) : (
              <div className="mt-2 flex items-center justify-between gap-2">
                <span className="truncate font-mono text-[10px] text-muted-foreground" title={shownSourceUrl}>
                  {shownSourceUrl}
                </span>
                <button
                  type="button"
                  onClick={startEdit}
                  className="flex shrink-0 items-center gap-1 rounded px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground active:bg-accent"
                >
                  <Settings2 className="size-3" />
                  切换更新源
                </button>
              </div>
            )}

            {info?.note && (
              <div className="mt-3 max-h-32 overflow-y-auto whitespace-pre-wrap rounded-md border border-border bg-background/40 p-2.5 font-mono text-[10px] leading-relaxed text-muted-foreground">
                {info.note}
              </div>
            )}

            {downloading && (
              <div className="mt-3">
                <div className="flex justify-between font-mono text-[10px] text-muted-foreground">
                  <span>下载进度</span>
                  <span className="tabular-nums">{info.progress ?? 0}%</span>
                </div>
                <div className="mt-1 h-1.5 overflow-hidden rounded-full bg-border">
                  <div
                    className="h-full rounded-full bg-primary transition-all"
                    style={{ width: `${info.progress ?? 0}%` }}
                  />
                </div>
              </div>
            )}

            <p
              className={cn(
                'mt-3 font-mono text-[10px] leading-relaxed',
                info?.state === 'error' ? 'text-destructive' : info?.state === 'uptodate' ? 'text-success' : 'text-muted-foreground',
              )}
            >
              {native
                ? info?.message || '点击「检查更新」获取最新编译版本'
                : '演示环境：在线更新需在安卓真机运行，可直接打开 GitHub Releases 下载安装包。'}
            </p>

            <div className="mt-4 flex flex-wrap items-center gap-2">
              {native ? (
                <>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    className="tool-btn h-8 px-3 text-xs"
                    disabled={checking || downloading}
                    onClick={check}
                  >
                    <RefreshCw className={cn('size-3.5', checking && 'animate-spin')} />
                    检查更新
                  </Button>
                  {available && info?.state === 'available' && (
                    <Button type="button" size="sm" className="h-8 px-3 text-xs" onClick={download}>
                      <Download className="size-3.5" />
                      下载新版本
                    </Button>
                  )}
                  {info?.state === 'downloaded' && (
                    <Button type="button" size="sm" className="h-8 px-3 text-xs" onClick={install}>
                      <CheckCircle2 className="size-3.5" />
                      安装更新
                    </Button>
                  )}
                </>
              ) : null}
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-8 px-2 text-xs text-muted-foreground"
                onClick={openReleases}
              >
                <ExternalLink className="size-3.5" />
                Releases
              </Button>
            </div>

            <p className="mt-3 border-t border-border pt-2.5 font-mono text-[10px] leading-relaxed text-muted-foreground">
              更新优先从个人服务器（飞牛 NAS · wzj423.wicp.net）获取，连不上时自动回退 GitHub Releases；下载后按 SHA256 校验完整性。安装时若系统提示「未知来源」，请允许本应用安装应用后返回点击「安装更新」。
            </p>
          </div>
        </div>
      )}
    </>
  );
}
