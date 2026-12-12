import { useState } from 'react';
import { Check, KeyRound, Pencil, Plus, Trash2, X } from 'lucide-react';
import { toast } from 'sonner';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { addCred, listCreds, removeCred, updateCred, type ICredential } from '@/lib/credentials';

export default function CredsPage() {
  const [creds, setCreds] = useState<ICredential[]>(() => listCreds());
  const [label, setLabel] = useState('');
  const [user, setUser] = useState('admin');
  const [pass, setPass] = useState('');
  const [editingId, setEditingId] = useState('');
  const [draft, setDraft] = useState({ label: '', user: 'admin', pass: '' });

  const submit = () => {
    if (!pass.trim()) {
      toast.error('请填写密码');
      return;
    }
    setCreds(addCred({ label, user, pass }));
    setLabel('');
    setPass('');
    setUser('admin');
    toast.success('已加入常用密码');
  };

  const startEdit = (item: ICredential) => {
    setEditingId(item.id);
    setDraft({ label: item.label, user: item.user, pass: item.pass });
  };

  const saveEdit = () => {
    setCreds(updateCred(editingId, draft));
    setEditingId('');
    toast.success('已保存修改');
  };

  return (
    <div className="px-4 py-4 md:px-6 md:py-5">
      <div className="flex items-start gap-2 rounded-md border border-border bg-card/60 px-3 py-2.5">
        <KeyRound className="mt-0.5 size-3.5 shrink-0 text-primary" />
        <p className="text-[11px] leading-relaxed text-muted-foreground">
          这里维护自己的常用密码库：预览和登录时会自动按顺序试连，命中即记到设备上。用户名默认 admin，可自行修改。
          <span className="block mt-1 text-muted-foreground/70">凭据只存在本机，不上传任何服务器。</span>
        </p>
      </div>

      <div className="mt-4 rounded-md border border-border bg-card/40 p-3">
        <div className="font-mono text-[10px] uppercase tracking-[0.14em] text-muted-foreground">新增一条</div>
        <div className="mt-2 space-y-2">
          <Input
            value={label}
            onChange={(event) => setLabel(event.target.value)}
            placeholder="备注名，如 3 楼枪机"
            spellCheck={false}
            className="h-9 bg-background text-xs"
          />
          <div className="grid grid-cols-2 gap-2">
            <Input
              value={user}
              onChange={(event) => setUser(event.target.value)}
              placeholder="用户名"
              spellCheck={false}
              className="h-9 bg-background font-mono text-xs"
            />
            <Input
              value={pass}
              onChange={(event) => setPass(event.target.value)}
              placeholder="密码"
              spellCheck={false}
              className="h-9 bg-background font-mono text-xs"
            />
          </div>
          <Button type="button" className="h-9 w-full" onClick={submit} disabled={pass.trim().length === 0}>
            <Plus className="size-3.5" />
            添加
          </Button>
        </div>
      </div>

      <div className="mt-4">
        <div className="mb-2 flex items-center justify-between">
          <span className="text-sm font-medium text-foreground">已保存</span>
          <span className="font-mono text-[10px] text-muted-foreground">{creds.length} 条</span>
        </div>

        {creds.length === 0 ? (
          <div className="rounded-md border border-dashed border-border px-3 py-6 text-center text-[11px] text-muted-foreground">
            还没有自定义密码。预览时自动试连成功的账号也会自动存到这里。
          </div>
        ) : (
          <div className="overflow-hidden rounded-md border border-border">
            {creds.map((item) => (
              <div key={item.id} className="border-b border-border last:border-0">
                {editingId === item.id ? (
                  <div className="space-y-2 p-3">
                    <Input
                      value={draft.label}
                      onChange={(event) => setDraft((prev) => ({ ...prev, label: event.target.value }))}
                      placeholder="备注名"
                      className="h-8 bg-background text-xs"
                    />
                    <div className="grid grid-cols-2 gap-2">
                      <Input
                        value={draft.user}
                        onChange={(event) => setDraft((prev) => ({ ...prev, user: event.target.value }))}
                        placeholder="用户名"
                        className="h-8 bg-background font-mono text-xs"
                      />
                      <Input
                        value={draft.pass}
                        onChange={(event) => setDraft((prev) => ({ ...prev, pass: event.target.value }))}
                        placeholder="密码"
                        className="h-8 bg-background font-mono text-xs"
                      />
                    </div>
                    <div className="flex gap-2">
                      <Button type="button" size="sm" className="h-8 flex-1" onClick={saveEdit}>
                        <Check className="size-3.5" />
                        保存
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        className="h-8 flex-1"
                        onClick={() => setEditingId('')}
                      >
                        <X className="size-3.5" />
                        取消
                      </Button>
                    </div>
                  </div>
                ) : (
                  <div className="flex items-center gap-2 px-3 py-2.5">
                    <div className="min-w-0 flex-1">
                      <div className="truncate text-xs text-foreground">{item.label}</div>
                      <div className="mt-0.5 flex items-center gap-1.5 font-mono text-[10px] text-muted-foreground">
                        <span>{item.user}</span>
                        <span className="text-border">/</span>
                        <span>{item.pass ? '••••••' : '(空)'}</span>
                        {item.hits > 0 && <span className="text-primary/70">命中 {item.hits}</span>}
                      </div>
                    </div>
                    <button
                      type="button"
                      aria-label="编辑"
                      onClick={() => startEdit(item)}
                      className="grid size-8 shrink-0 place-items-center rounded-sm border border-border text-muted-foreground active:bg-accent"
                    >
                      <Pencil className="size-3.5" />
                    </button>
                    <button
                      type="button"
                      aria-label="删除"
                      onClick={() => {
                        setCreds(removeCred(item.id));
                        toast.success('已删除');
                      }}
                      className="grid size-8 shrink-0 place-items-center rounded-sm border border-border text-destructive active:bg-destructive/10"
                    >
                      <Trash2 className="size-3.5" />
                    </button>
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
}