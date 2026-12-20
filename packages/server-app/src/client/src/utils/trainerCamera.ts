export const TRAINER_CAMERA_PATH = '/api/trainer-camera';

export interface TrainerCameraMetrics {
  reps: string;
  timing: string;
  joint: string;
  cue: string;
}

const SEND_INTERVAL_MS = 200;
const MAX_EDGE = 480;

export function shareTrainerCamera(profile: string, onError: () => void) {
  const preview = document.createElement('canvas');
  const context = preview.getContext('2d');
  let inFlight: AbortController | undefined;
  let stopped = false;
  let nextFrameAt = 0;

  return {
    send(source: HTMLCanvasElement, mirror: boolean, metrics: TrainerCameraMetrics | undefined, now: number) {
      if (stopped || !context || inFlight || now < nextFrameAt) return;
      nextFrameAt = now + SEND_INTERVAL_MS;

      const scale = Math.min(1, MAX_EDGE / Math.max(source.width, source.height));
      const width = Math.max(1, Math.round(source.width * scale));
      const height = Math.max(1, Math.round(source.height * scale));
      if (width !== preview.width || height !== preview.height) {
        preview.width = width;
        preview.height = height;
      }
      context.setTransform(mirror ? -1 : 1, 0, 0, 1, mirror ? width : 0, 0);
      context.drawImage(source, 0, 0, width, height);
      const jpeg = preview.toDataURL('image/jpeg', 0.55).split(',')[1];
      const controller = new AbortController();
      inFlight = controller;
      const timeout = window.setTimeout(() => controller.abort(), 1_000);
      void fetch(TRAINER_CAMERA_PATH, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ profile, jpeg, metrics }),
        signal: controller.signal,
        redirect: 'error',
      }).then(response => {
        if (response.status !== 204 && !stopped) onError();
      }).catch(() => {
        if (!stopped) onError();
      }).finally(() => {
        clearTimeout(timeout);
        inFlight = undefined;
      });
    },
    stop() {
      stopped = true;
      inFlight?.abort();
    },
  };
}
