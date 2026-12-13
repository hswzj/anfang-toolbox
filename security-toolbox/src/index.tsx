import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import RootRouter from '@/components/RootRouter';
import { bootstrapTheme } from '@/lib/theme';
import './index.css';

bootstrapTheme();

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <RootRouter />
  </StrictMode>,
);