import { Routes, Route } from 'react-router-dom';
import { Layout } from '@/components/Layout';
import DiscoverPage from '@/pages/Discover/DiscoverPage';
import ToolsPage from '@/pages/Tools/ToolsPage';
import CapturePage from '@/pages/Capture/CapturePage';
import NotFoundPage from '@/pages/NotFoundPage/NotFoundPage';
import LivePage from '@/pages/Live/LivePage';
import CredsPage from '@/pages/Creds/CredsPage';

export default function App() {
  return (
    <Routes>
      <Route element={<Layout />}>
        <Route index element={<DiscoverPage />} />
        <Route path="tools" element={<ToolsPage />} />
        <Route path="capture" element={<CapturePage />} />
        <Route path="creds" element={<CredsPage />} />
      </Route>
      <Route path="live" element={<LivePage />} />
      <Route path="*" element={<NotFoundPage />} />
    </Routes>
  );
}