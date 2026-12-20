import { createRoot } from 'react-dom/client';
import { MuscleRecoveryMap, ReadinessBusyError, type MuscleReadinessResult } from './components/MuscleRecoveryMap';
import { hexToRgba } from './utils/units';
import './index.css';

const params = new URLSearchParams(window.location.search);
const root = document.documentElement;
root.dataset.theme = params.get('theme') === 'light' ? 'light' : 'dark';
const accent = params.get('accent') ?? '';
if (/^#[\da-f]{6}$/i.test(accent)) {
  root.style.setProperty('--accent-primary', accent);
  root.style.setProperty('--accent-glow', hexToRgba(accent, 0.35));
  root.style.setProperty('--accent-muted', hexToRgba(accent, 0.15));
}

const requestEvent = 'swonal-readiness-request';
const responseEvent = 'swonal-readiness-response';
let lastRequestId = 0;

function loadReadiness(signal: AbortSignal): Promise<MuscleReadinessResult> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException('Readiness request cancelled', 'AbortError'));
      return;
    }
    const id = ++lastRequestId;
    const timer = window.setTimeout(() => fail(new Error('Readiness request timed out')), 8_000);
    function cleanUp() {
      window.clearTimeout(timer);
      document.removeEventListener(responseEvent, receive);
      signal.removeEventListener('abort', abort);
    }
    function fail(error: Error) {
      cleanUp();
      reject(error);
    }
    function abort() {
      fail(new DOMException('Readiness request cancelled', 'AbortError'));
    }
    function receive(event: Event) {
      const response = JSON.parse((event as CustomEvent<string>).detail) as {
        id: number;
        data?: MuscleReadinessResult | { retryAfterMs: number };
      };
      if (response.id !== id) return;
      if (!response.data) {
        fail(new Error('Readiness request failed'));
        return;
      }
      if ('retryAfterMs' in response.data) {
        fail(new ReadinessBusyError(response.data.retryAfterMs));
        return;
      }
      cleanUp();
      resolve(response.data);
    }
    document.addEventListener(responseEvent, receive);
    signal.addEventListener('abort', abort, { once: true });
    document.dispatchEvent(new CustomEvent(requestEvent, { detail: String(id) }));
  });
}

createRoot(document.getElementById('root')!).render(
  <div className="swonal-canvas min-h-screen" style={{ color: 'var(--text-primary)' }}>
    <main className="mx-auto max-w-6xl px-4 py-4 lg:px-6 lg:py-6">
      <MuscleRecoveryMap loadReadiness={loadReadiness} unit={params.get('unit') === 'KG' ? 'KG' : 'LB'} />
    </main>
  </div>
);
