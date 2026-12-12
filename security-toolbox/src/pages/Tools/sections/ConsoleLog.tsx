import { useEffect, useRef } from 'react';
import type { ConsoleTone, IConsoleLine } from '@/data/tools';
import { cn } from '@/lib/utils';

const TONE: Record<ConsoleTone, string> = {
  plain: 'text-foreground/90',
  ok: 'text-success',
  warn: 'text-warning',
  err: 'text-destructive',
  dim: 'text-muted-foreground',
};

interface ConsoleLogProps {
  lines: IConsoleLine[];
  placeholder: string;
  height?: string;
}

export default function ConsoleLog({ lines, placeholder, height = 'h-[300px]' }: ConsoleLogProps) {
  const bottomRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    bottomRef.current?.scrollIntoView({ block: 'nearest' });
  }, [lines.length]);

  return (
    <div className={cn('overflow-y-auto rounded-md border border-border bg-background p-4', height)}>
      {lines.length === 0 ? (
        <p className="font-mono text-[12px] text-muted-foreground">{placeholder}</p>
      ) : (
        <div className="space-y-0.5">
          {lines.map((line) => (
            <div key={line.id} className={cn('whitespace-pre-wrap font-mono text-[12px] leading-6', TONE[line.tone])}>
              {line.text || '\u00A0'}
            </div>
          ))}
          <div ref={bottomRef} />
        </div>
      )}
    </div>
  );
}