import { useSearchParams } from 'react-router-dom';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import PingTool from '@/pages/Tools/sections/PingTool';
import IpScanTool from '@/pages/Tools/sections/IpScanTool';
import TracertTool from '@/pages/Tools/sections/TracertTool';
import CapacityTool from '@/pages/Tools/sections/CapacityTool';
import WifiTool from '@/pages/Tools/sections/WifiTool';

export default function ToolsPage() {
  const [params] = useSearchParams();
  const host = params.get('host') ?? '';

  return (
    <div className="tools-page px-4 py-4 md:px-6 md:py-5">
      <Tabs defaultValue="ping">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <TabsList className="h-auto w-full flex-wrap justify-start gap-1 rounded-lg border border-border bg-card/60 p-1">
            <TabsTrigger value="ping" className="tool-tab">Ping 探测</TabsTrigger>
            <TabsTrigger value="ipscan" className="tool-tab">IP 地址扫描</TabsTrigger>
            <TabsTrigger value="tracert" className="tool-tab">Tracert 路由</TabsTrigger>
            <TabsTrigger value="capacity" className="tool-tab">录像容量</TabsTrigger>
            <TabsTrigger value="wifi" className="tool-tab">WiFi 信号</TabsTrigger>
          </TabsList>
          <span className="hidden font-mono text-[10px] text-muted-foreground sm:inline">输出结果为本机实时数据 · 容量按 CBR 码率估算</span>
        </div>

        <TabsContent value="ping" className="mt-4">
          <div className="rounded-md border border-border bg-card/30 p-5">
            <PingTool initialHost={host} />
          </div>
        </TabsContent>
        <TabsContent value="ipscan" className="mt-4">
          <div className="rounded-md border border-border bg-card/30 p-5">
            <IpScanTool />
          </div>
        </TabsContent>
        <TabsContent value="tracert" className="mt-4">
          <div className="rounded-md border border-border bg-card/30 p-5">
            <TracertTool />
          </div>
        </TabsContent>
        <TabsContent value="capacity" className="mt-4">
          <div className="rounded-md border border-border bg-card/30 p-5">
            <CapacityTool />
          </div>
        </TabsContent>
        <TabsContent value="wifi" className="mt-4">
          <div className="rounded-md border border-border bg-card/30 p-5">
            <WifiTool />
          </div>
        </TabsContent>
      </Tabs>
    </div>
  );
}