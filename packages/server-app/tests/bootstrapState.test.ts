import { describe, expect, it } from 'vitest';
import {
  completeBootstrapLoad,
  failBootstrapLoad,
  formatBootstrapError,
  INITIAL_BOOTSTRAP_STATE,
  markBootstrapSlow,
  pickInitialExerciseId,
  shouldShowBootstrapScreen,
  startBootstrapLoad,
} from '../src/client/src/utils/bootstrapState';

describe('bootstrapState', () => {
  it('shows the bootstrap loading screen until the first /api/state load completes', () => {
    expect(shouldShowBootstrapScreen(INITIAL_BOOTSTRAP_STATE)).toBe(true);

    const loading = startBootstrapLoad(INITIAL_BOOTSTRAP_STATE);
    expect(loading.status).toBe('loading');
    expect(loading.isRefreshing).toBe(true);
    expect(loading.attempt).toBe(1);
    expect(shouldShowBootstrapScreen(loading)).toBe(true);

    const slow = markBootstrapSlow(loading);
    expect(slow.isSlow).toBe(true);
    expect(shouldShowBootstrapScreen(slow)).toBe(true);

    const ready = completeBootstrapLoad(slow);
    expect(ready.status).toBe('ready');
    expect(ready.hasLoadedOnce).toBe(true);
    expect(ready.isRefreshing).toBe(false);
    expect(ready.isSlow).toBe(false);
    expect(ready.error).toBeNull();
    expect(shouldShowBootstrapScreen(ready)).toBe(false);
  });

  it('transitions to error state on initial failure and recovers cleanly on retry', () => {
    const loading = startBootstrapLoad(INITIAL_BOOTSTRAP_STATE);
    const failed = failBootstrapLoad(loading, 'Request timed out');
    expect(failed.status).toBe('error');
    expect(failed.hasLoadedOnce).toBe(false);
    expect(failed.isRefreshing).toBe(false);
    expect(failed.error).toBe('Request timed out');
    expect(shouldShowBootstrapScreen(failed)).toBe(true);

    const retrying = startBootstrapLoad(failed);
    expect(retrying.status).toBe('loading');
    expect(retrying.error).toBeNull();
    expect(retrying.attempt).toBe(2);
    expect(shouldShowBootstrapScreen(retrying)).toBe(true);

    const recovered = completeBootstrapLoad(retrying);
    expect(recovered.status).toBe('ready');
    expect(recovered.hasLoadedOnce).toBe(true);
    expect(shouldShowBootstrapScreen(recovered)).toBe(false);
  });

  it('keeps the main UI visible during background refreshes and background refresh errors', () => {
    const ready = completeBootstrapLoad(startBootstrapLoad(INITIAL_BOOTSTRAP_STATE));

    const refreshing = startBootstrapLoad(ready);
    expect(refreshing.status).toBe('ready');
    expect(refreshing.isRefreshing).toBe(true);
    expect(shouldShowBootstrapScreen(refreshing)).toBe(false);

    // Slow indicator is only for the blocking initial load.
    expect(markBootstrapSlow(refreshing).isSlow).toBe(false);

    const bgFailed = failBootstrapLoad(refreshing, 'Server returned HTTP 503');
    expect(bgFailed.status).toBe('ready');
    expect(bgFailed.hasLoadedOnce).toBe(true);
    expect(bgFailed.error).toBe('Server returned HTTP 503');
    expect(shouldShowBootstrapScreen(bgFailed)).toBe(false);
  });

  it('formats HTTP, timeout, and network errors into clear user-facing messages', () => {
    expect(formatBootstrapError(null, 401)).toContain('HTTP 401');
    expect(formatBootstrapError(null, 503)).toContain('HTTP 503');
    expect(formatBootstrapError(null, 404)).toContain('HTTP 404');

    const abortErr = new Error('aborted');
    abortErr.name = 'AbortError';
    expect(formatBootstrapError(abortErr)).toContain('timed out');

    expect(formatBootstrapError(new Error('Failed to fetch'))).toContain('Failed to fetch');
    expect(formatBootstrapError(null)).toContain('network connection');
  });

  it('picks Bench Press or first exercise initially without overwriting an existing selection', () => {
    const list = [
      { id: 'ex-1', name: 'Bicep Curl' },
      { id: 'ex-2', name: 'Bench Press' },
    ];
    expect(pickInitialExerciseId('', list)).toBe('ex-2');
    expect(pickInitialExerciseId('ex-1', list)).toBe('ex-1');
    expect(pickInitialExerciseId('', [{ id: 'ex-1', name: 'Bicep Curl' }])).toBe('ex-1');
    expect(pickInitialExerciseId('', [])).toBe('');
  });
});
