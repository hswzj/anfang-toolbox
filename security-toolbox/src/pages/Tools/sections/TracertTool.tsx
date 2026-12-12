import { useEffect, useRef, useState } from 'react';
import { GitBranch, Play } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { MOCK_HOPS, type ConsoleTone, type IConsoleLine } from '@/data/tools';
import { isValidIPv4, sleep } from '@/lib/net';
import { hasNative, nativeTracert, subscribeNative } from '@/lib/native';
import ConsoleLog from '@/pages/Tools/sections/ConsoleLog';

export default function TracertTool() {
  const [target, setTarget] = useState('192.168.1.64');
  const [lines, setLines] = useState<IConsoleLine[]>([]);
  const [running, setRunning] = useState(false);
  const seqRef = useRef(0);
  const native = hasNative();

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      if (event.task !== 'tracert') return;
      if (event.kind === 'line') {
        seqRef.current += 1;
        const line: IConsoleLine = { id: `n-${seqRef.current}`, text: event.text, tone: event.tone };
        setLines((prev) => [...prev, line]);
      }
      if (event.kind === 'done') {
        setRunning(false);
      }
    });
  }, [native]);

  const push = (text: string, tone: ConsoleTone = 'plain') => {
    seqRef.current += 1;
    setLines((prev) => [...prev, { id: `t-${seqRef.current}`, text, tone }]);
  };

  const run = async () => {
    if (running) return;
    if (!isValidIPv4(target)) {
      setLines([{ id: 't-0', text: '目标地址格式不正确，请检查 IP', tone: 'err' }]);
      return;
    }

    seqRef.current = 0;
    setLines([]);
    setRunning(true);

    if (native) {
      nativeTracert(target);
      return;
    }

    push(`通过最多 30 个跃点跟踪到 ${target} 的路由:`);

    for (const hop of MOCK_HOPS) {
      await sleep(560);
      const ms = hop.ms
        .map((value) => `${value} ms`)
        .join('  ')
        .padEnd(24, ' ');
      push(`${String(hop.hop).padStart(2, ' ')}    ${ms}${hop.ip}${hop.note ? `  [${hop.note}]` : ''}`, hop.hop === MOCK_HOPS.length ? 'ok' : 'plain');
    }

    push('', 'dim');
    push('跟踪完成。', 'dim');
    setRunning(false);
  };

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-3">
        <div className="w-full min-w-0 sm:min-w-[240px] sm:flex-1">
          <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
            目标地址
          </label>
          <Input
            value={target}
            spellCheck={false}
            onChange={(event) => setTarget(event.target.value)}
            className="h-9 bg-background font-mono text-xs"
            placeholder="192.168.1.64"
          />
        </div>
        <Button type="button" className="h-9 w-full sm:w-auto" onClick={run} disabled={running}>
          <Play className="size-3.5" />
          {running ? '跟踪中…' : '开始跟踪'}
        </Button>
      </div>

      <div className="flex items-start gap-2 rounded-md border border-border bg-card/40 px-3 py-2.5">
        <GitBranch className="mt-0.5 size-3.5 shrink-0 text-muted-foreground" />
        <p className="text-[11px] leading-relaxed text-muted-foreground">
          用于排查跨网段、跨交换机的链路损耗：某一跳开始延迟陡增，通常指向该跳的上联端口、光模块或运营商线路。
        </p>
      </div>

      <ConsoleLog lines={lines} placeholder="输入目标地址后点击「开始跟踪」，逐跳显示路由路径与往返延迟。" />
    </div>
  );
}