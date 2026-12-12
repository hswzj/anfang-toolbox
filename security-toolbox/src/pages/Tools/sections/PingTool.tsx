import { useEffect, useRef, useState } from 'react';
import { Eraser, Play, Square } from 'lucide-react';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import type { ConsoleTone, IConsoleLine } from '@/data/tools';
import { isValidIPv4, sleep } from '@/lib/net';
import { hasNative, nativePing, nativeStop, subscribeNative } from '@/lib/native';
import ConsoleLog from '@/pages/Tools/sections/ConsoleLog';

interface PingToolProps {
  initialHost?: string;
}

export default function PingTool({ initialHost }: PingToolProps) {
  const [target, setTarget] = useState(initialHost && initialHost.length > 0 ? initialHost : '192.168.1.64');
  const [count, setCount] = useState('4');
  const [lines, setLines] = useState<IConsoleLine[]>([]);
  const [running, setRunning] = useState(false);
  const seqRef = useRef(0);
  const cancelRef = useRef(false);
  const native = hasNative();

  useEffect(() => {
    if (!native) return;
    return subscribeNative((event) => {
      if (event.task !== 'ping') return;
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
    const line: IConsoleLine = { id: `p-${seqRef.current}`, text, tone };
    setLines((prev) => [...prev, line]);
  };

  const run = async () => {
    if (running) return;
    if (!isValidIPv4(target)) {
      setLines([{ id: `p-${seqRef.current + 1}`, text: '目标地址格式不正确，请检查 IP', tone: 'err' }]);
      return;
    }

    const total = Number(count);
    seqRef.current = 0;
    cancelRef.current = false;
    setLines([]);
    setRunning(true);

    if (native) {
      nativePing(target, total);
      return;
    }

    push(`正在 Ping ${target} 具有 32 字节的数据:`);
    const times: number[] = [];

    for (let i = 1; i <= total; i += 1) {
      await sleep(600);
      if (cancelRef.current) break;
      const time = 1 + Math.floor(Math.random() * 9);
      times.push(time);
      push(`来自 ${target} 的回复: 字节=32 时间=${time}ms TTL=64`, 'ok');
    }

    if (cancelRef.current) {
      push('^C 已中断', 'warn');
    } else if (times.length > 0) {
      const lost = total - times.length;
      const min = Math.min(...times);
      const max = Math.max(...times);
      const avg = Math.round(times.reduce((a, b) => a + b, 0) / times.length);
      push('', 'dim');
      push(`${target} 的 Ping 统计信息:`, 'dim');
      push(
        `    数据包: 已发送 = ${total}，已接收 = ${times.length}，丢失 = ${lost} (${Math.round((lost / total) * 100)}% 丢失)`,
        'dim',
      );
      push('往返行程的估计时间(以毫秒为单位):', 'dim');
      push(`    最短 = ${min}ms，最长 = ${max}ms，平均 = ${avg}ms`, 'dim');
    }

    setRunning(false);
  };

  const stop = () => {
    cancelRef.current = true;
    if (native) nativeStop();
  };

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-end gap-3">
        <div className="w-full min-w-0 sm:min-w-[220px] sm:flex-1">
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
        <div className="flex w-full flex-wrap items-end gap-2 sm:w-auto sm:flex-1 sm:gap-3">
          <div className="w-[96px] shrink-0">
            <label className="mb-1.5 block font-mono text-[10px] uppercase tracking-[0.16em] text-muted-foreground">
              次数
            </label>
            <Select value={count} onValueChange={setCount}>
              <SelectTrigger className="h-9 bg-background font-mono text-xs">
                <SelectValue />
              </SelectTrigger>
              <SelectContent>
                <SelectItem value="4">4 次</SelectItem>
                <SelectItem value="8">8 次</SelectItem>
                <SelectItem value="16">16 次</SelectItem>
              </SelectContent>
            </Select>
          </div>
          {running ? (
            <Button
              type="button"
              variant="outline"
              className="tool-btn h-9 min-w-0 flex-1"
              onClick={stop}
            >
              <Square className="size-3.5" />
              停止
            </Button>
          ) : (
            <Button type="button" className="h-9 min-w-0 flex-1" onClick={run}>
              <Play className="size-3.5" />
              开始 Ping
            </Button>
          )}
          <Button
            type="button"
            variant="outline"
            className="tool-btn h-9 shrink-0 px-2.5 text-xs text-muted-foreground"
            onClick={() => setLines([])}
            disabled={running}
            aria-label="清空输出"
          >
            <Eraser className="size-3.5" />
            清空
          </Button>
        </div>
      </div>

      <ConsoleLog lines={lines} placeholder="输入目标地址后点击「开始 Ping」，实时输出链路探测结果。" />
    </div>
  );
}