import { BrowserRouter, HashRouter } from 'react-router-dom';
import { ErrorBoundary } from 'react-error-boundary';
import { ErrorFallback } from '@/components/ErrorFallback';
import App from '@/app';

const isLocalFile = window.location.protocol === 'file:';
const basename = isLocalFile ? undefined : import.meta.env.MIAODA_CLIENT_BASE_PATH || '/';

export default function RootRouter() {
  const content = (
    <ErrorBoundary FallbackComponent={ErrorFallback}>
      <App />
    </ErrorBoundary>
  );

  if (isLocalFile) {
    return <HashRouter>{content}</HashRouter>;
  }

  return <BrowserRouter basename={basename}>{content}</BrowserRouter>;
}