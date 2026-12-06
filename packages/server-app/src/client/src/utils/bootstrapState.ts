export type BootstrapStatus = 'loading' | 'ready' | 'error';

export interface BootstrapState {
  status: BootstrapStatus;
  hasLoadedOnce: boolean;
  isRefreshing: boolean;
  isSlow: boolean;
  error: string | null;
  attempt: number;
}

export const BOOTSTRAP_SLOW_THRESHOLD_MS = 2500;
export const BOOTSTRAP_TIMEOUT_MS = 15000;

export const INITIAL_BOOTSTRAP_STATE: BootstrapState = {
  status: 'loading',
  hasLoadedOnce: false,
  isRefreshing: true,
  isSlow: false,
  error: null,
  attempt: 0,
};

export function startBootstrapLoad(prev: BootstrapState): BootstrapState {
  return {
    ...prev,
    status: prev.hasLoadedOnce ? 'ready' : 'loading',
    isRefreshing: true,
    isSlow: false,
    error: prev.hasLoadedOnce ? prev.error : null,
    attempt: prev.attempt + 1,
  };
}

export function markBootstrapSlow(prev: BootstrapState): BootstrapState {
  if (!prev.isRefreshing || prev.hasLoadedOnce) return prev;
  return {
    ...prev,
    isSlow: true,
  };
}

export function completeBootstrapLoad(prev: BootstrapState): BootstrapState {
  return {
    ...prev,
    status: 'ready',
    hasLoadedOnce: true,
    isRefreshing: false,
    isSlow: false,
    error: null,
  };
}

export function failBootstrapLoad(prev: BootstrapState, error: string): BootstrapState {
  return {
    ...prev,
    status: prev.hasLoadedOnce ? 'ready' : 'error',
    isRefreshing: false,
    isSlow: false,
    error,
  };
}

export function shouldShowBootstrapScreen(state: BootstrapState): boolean {
  return !state.hasLoadedOnce;
}

export function formatBootstrapError(err: unknown, httpStatus?: number): string {
  if (typeof httpStatus === 'number' && httpStatus > 0) {
    if (httpStatus === 401 || httpStatus === 403) {
      return `Authentication required (HTTP ${httpStatus}). Refresh and unlock Swonal.`;
    }
    if (httpStatus >= 500) {
      return `Swonal server returned HTTP ${httpStatus}. It may still be starting up.`;
    }
    return `Unable to load gym state (HTTP ${httpStatus}).`;
  }

  if (err instanceof Error) {
    if (err.name === 'AbortError') {
      return 'Request timed out while connecting to the Swonal server.';
    }
    if (err.message) {
      return `Unable to reach Swonal server: ${err.message}`;
    }
  }

  return 'Unable to reach the Swonal server. Check your network connection and retry.';
}

export function pickInitialExerciseId(
  currentExerciseId: string,
  exercises: ReadonlyArray<{ id: string; name: string }>
): string {
  if (currentExerciseId || exercises.length === 0) return currentExerciseId;
  const bench = exercises.find((e) => e.name === 'Bench Press') ?? exercises[0];
  return bench.id;
}
