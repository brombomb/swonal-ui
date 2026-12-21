import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { BicepsFlexed, Camera, CircleCheck, Dumbbell, Menu, Timer, Video } from 'lucide-react';
import type { PoseLandmarker } from '@mediapipe/tasks-vision';
import { JOINTS, jointAngle, RepMotionTracker, type RepFeedback } from '../utils/liveRepMotion';
import { applyWidestZoom, cameraConstraints, zoomRange } from '../utils/poseCamera';
import { landmarkInFrame, PoseOverlay, visibleLeg, type LegChain } from '../utils/poseOverlay';
import { shareTrainerCamera, TRAINER_CAMERA_PATH, type TrainerCameraMetrics } from '../utils/trainerCamera';
import type { TelemetryFrame } from '../types';
import modelUrl from '../assets/pose_landmarker_lite.task?url';
import loaderUrl from '../../../../node_modules/@mediapipe/tasks-vision/wasm/vision_wasm_nosimd_internal.js?url';
import wasmUrl from '../../../../node_modules/@mediapipe/tasks-vision/wasm/vision_wasm_nosimd_internal.wasm?url';

const bodyConnections = [
  [11, 12], [11, 23], [12, 24], [23, 24],
  [11, 13], [13, 15], [12, 14], [14, 16],
  [23, 25], [25, 27], [27, 31], [24, 26], [26, 28], [28, 32],
] as const;

interface Props {
  enabled: boolean;
  onEnabledChange: (enabled: boolean) => void;
  targetReps?: number;
  lowerBody: boolean;
  movementKey: string;
  trackedByTrainer: boolean;
  repCount: number;
  subscribeLiveTelemetry: (listener: (frame: TelemetryFrame) => void) => () => void;
  weightEngaged: boolean;
  trainerConnected: boolean;
  profileId?: string;
}

export function LiveRepAnalysis({
  enabled, onEnabledChange, targetReps, lowerBody, movementKey, trackedByTrainer, repCount, weightEngaged,
  trainerConnected, subscribeLiveTelemetry, profileId,
}: Props) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const set = useRef<{ tracker: RepMotionTracker; reps: number } | null>(null);
  const legFocus = useRef(lowerBody);

  const sender = useRef<ReturnType<typeof shareTrainerCamera> | null>(null);
  const trainerMetrics = useRef<TrainerCameraMetrics>();
  const cameraMirrored = useRef(true);
  const [canShowOnTrainer, setCanShowOnTrainer] = useState(false);
  const [showOnTrainer, setShowOnTrainer] = useState(false);
  const [shareError, setShareError] = useState('');

  const [loading, setLoading] = useState(false);
  const [message, setMessage] = useState('');
  const [cameraSource, setCameraSource] = useState('front');
  const [widest, setWidest] = useState(false);
  const [cameraDevices, setCameraDevices] = useState<MediaDeviceInfo[]>([]);
  const [canRequestZoom, setCanRequestZoom] = useState(false);
  const [zoomMessage, setZoomMessage] = useState('');
  const [mirrored, setMirrored] = useState(true);
  const [poseInFrame, setPoseInFrame] = useState(false);
  const [feedback, setFeedback] = useState<RepFeedback>({});

  useEffect(() => {
    if (!enabled || !profileId || window.location.protocol !== 'https:') return;
    const probe = new AbortController();
    void fetch(TRAINER_CAMERA_PATH, { cache: 'no-store', redirect: 'error', signal: probe.signal })
      .then(response => {
        if (!probe.signal.aborted) setCanShowOnTrainer(response.status === 204);
      }).catch(() => {});
    return () => probe.abort();
  }, [enabled, profileId]);

  useLayoutEffect(() => {
    if (!enabled) {
      setCanShowOnTrainer(false);
      setShowOnTrainer(false);
      setShareError('');
    }
    if (!enabled || !showOnTrainer || !profileId) return;
    const sharing = shareTrainerCamera(profileId, () => {
      setShowOnTrainer(false);
      setShareError('Trainer preview stopped. Check the trainer and try again.');
    });
    sender.current = sharing;
    return () => {
      sender.current = null;
      sharing.stop();
    };
  }, [enabled, profileId, showOnTrainer]);

  const liveSet = trainerConnected && weightEngaged;
  const comparison = liveSet && poseInFrame ? feedback.comparison : undefined;
  const seconds = liveSet ? feedback.seconds : undefined;
  const reps = `${repCount}${targetReps === undefined ? '' : ` / ${targetReps}`}`;
  const timing = seconds === undefined ? '—' : `${seconds.toFixed(1)} s`;
  const joint = comparison?.joint.replace(/ movement$/, '') ?? '';
  const cue = comparison?.change.replace(/ (to|than) previous rep$/, '') ?? '';

  useLayoutEffect(() => {
    trainerMetrics.current = trackedByTrainer ? { reps, timing, joint, cue } : undefined;
  }, [reps, timing, joint, cue, trackedByTrainer]);

  useLayoutEffect(() => {
    legFocus.current = lowerBody;
    setPoseInFrame(false);
  }, [lowerBody]);

  useLayoutEffect(() => {
    setFeedback({});
    if (!enabled || loading || !trackedByTrainer || !trainerConnected) return;
    let observedWeightOff = false;
    const unsubscribe = subscribeLiveTelemetry(frame => {
      if (frame.snapshot) return;
      if (frame.link_lost || !frame.weight_enabled) {
        observedWeightOff = !frame.link_lost;
        if (set.current) {
          set.current = null;
          setFeedback({});
        }
        return;
      }
      const current = set.current;
      const reps = frame.rep_count;
      if (!current || reps < current.reps) {
        set.current = { tracker: new RepMotionTracker(!current && observedWeightOff && reps === 0), reps };
        observedWeightOff = false;
        setFeedback({});
      } else if (reps > current.reps) {
        setFeedback(current.tracker.finish(performance.now(), reps > current.reps + 1));
        current.reps = reps;
      }
    });
    return () => {
      unsubscribe();
      set.current = null;
    };
  }, [enabled, loading, movementKey, trackedByTrainer, trainerConnected, subscribeLiveTelemetry]);

  useEffect(() => {
    if (!enabled || !videoRef.current || !canvasRef.current) return;
    const video = videoRef.current;
    const canvas = canvasRef.current;
    const context = canvas.getContext('2d');
    if (!context) {
      setLoading(false);
      setMessage('The camera preview could not start.');
      onEnabledChange(false);
      return;
    }
    const overlay = new PoseOverlay();
    let stream: MediaStream | undefined;
    let model: PoseLandmarker | undefined;
    let cancelled = false;
    let frame = 0;
    let nextFrameAt = 0;
    let lastVideoTime = -1;
    let lastSampleAt = -Infinity;
    let staleTimer: number | undefined;
    let trackedLeg: LegChain | null = null;

    function stop(reason: string) {
      if (cancelled) return;
      setPoseInFrame(false);
      setLoading(false);
      setMessage(reason);
      onEnabledChange(false);
    }

    function onVisibilityChange() {
      if (document.hidden) stop('Camera stopped when you left the screen.');
    }
    document.addEventListener('visibilitychange', onVisibilityChange);

    function sampleRep(result: ReturnType<PoseLandmarker['detectForVideo']>, now: number) {
      if (!set.current || now - lastSampleAt < 100) return;
      lastSampleAt = now;
      const image = result.landmarks[0] ?? [];
      const world = result.worldLandmarks[0] ?? [];
      const angles = JOINTS.map(({ points: [first, center, last] }) => {
        if (legFocus.current && center !== trackedLeg?.hip && center !== trackedLeg?.knee && center !== trackedLeg?.ankle) {
          return null;
        }
        if (!landmarkInFrame(image[first]) || !landmarkInFrame(image[center]) || !landmarkInFrame(image[last])) return null;
        if (!world[first] || !world[center] || !world[last]) return null;
        const angle = jointAngle(world[first], world[center], world[last]);
        return Number.isFinite(angle) ? angle : null;
      });
      set.current.tracker.sample(angles, now);
    }

    function drawOverlay(painter: CanvasRenderingContext2D, result: ReturnType<PoseLandmarker['detectForVideo']>, now: number) {
      const points = overlay.update(result.landmarks[0] ?? [], now);
      trackedLeg = legFocus.current ? visibleLeg(points, trackedLeg) : null;
      const connections = legFocus.current
        ? trackedLeg ? [
          [trackedLeg.shoulder, trackedLeg.hip], [trackedLeg.hip, trackedLeg.knee], [trackedLeg.knee, trackedLeg.ankle],
        ] : []
        : bodyConnections;
      let visible = false;
      painter.beginPath();
      for (const [a, b] of connections) {
        const from = points[a];
        const to = points[b];
        if (!from || !to) continue;
        visible = true;
        painter.moveTo(from.x * canvas.width, from.y * canvas.height);
        painter.lineTo(to.x * canvas.width, to.y * canvas.height);
      }
      setPoseInFrame(visible);
      if (!visible) return;
      const width = Math.max(2, canvas.width * 0.006);
      painter.lineCap = 'round';
      painter.strokeStyle = 'rgba(8, 18, 24, .72)';
      painter.lineWidth = width + 2;
      painter.stroke();
      painter.strokeStyle = '#23e3ae';
      painter.lineWidth = width;
      painter.stroke();
    }

    function drawFrame(now: number) {
      if (cancelled || !model || !context) return;
      if (now >= nextFrameAt && video.readyState >= 2 && video.videoWidth > 0 && video.currentTime !== lastVideoTime) {
        lastVideoTime = video.currentTime;
        const beganAt = performance.now();
        try {
          const scale = Math.min(1, 640 / Math.max(video.videoWidth, video.videoHeight));
          const width = Math.round(video.videoWidth * scale);
          const height = Math.round(video.videoHeight * scale);
          if (canvas.width !== width || canvas.height !== height) {
            canvas.width = width;
            canvas.height = height;
            overlay.clear();
            trackedLeg = null;
          }
          // Analyze the same pixels that we present under the lines. The camera's
          // video can advance while inference runs.
          context.drawImage(video, 0, 0, canvas.width, canvas.height);
          const result = model.detectForVideo(canvas, now);
          drawOverlay(context, result, now);
          sampleRep(result, now);
        } catch {
          stop('Camera tracking stopped. Try turning the camera on again.');
          return;
        }
        try {
          sender.current?.send(canvas, cameraMirrored.current, trainerMetrics.current, now);
        } catch {
          setShowOnTrainer(false);
          setShareError('Trainer preview could not send an image.');
        }
        const frameInterval = Math.max(32, (performance.now() - beganAt) * 1.5);
        nextFrameAt = now + frameInterval;
        window.clearTimeout(staleTimer);
        staleTimer = window.setTimeout(() => {
          context.clearRect(0, 0, canvas.width, canvas.height);
          overlay.clear();
          trackedLeg = null;
          setPoseInFrame(false);
          set.current?.tracker.markVideoGap();
        }, Math.max(350, frameInterval * 2));
      }
      frame = requestAnimationFrame(drawFrame);
    }

    async function start() {
      try {
        const requestCamera = (requestZoom: boolean) => navigator.mediaDevices.getUserMedia({
          audio: false, video: cameraConstraints(cameraSource, requestZoom),
        });
        const camera = await requestCamera(widest).catch(error => {
          if (!widest || cancelled) throw error;
          return requestCamera(false);
        });
        if (cancelled) {
          camera.getTracks().forEach(track => track.stop());
          return;
        }
        stream = camera;
        const [track] = camera.getVideoTracks();
        track.addEventListener('ended', () => stop('Camera disconnected.'), { once: true });
        video.srcObject = camera;
        await video.play();
        if (cancelled) return;
        const facing = track.getSettings().facingMode;
        cameraMirrored.current = facing ? facing === 'user' : cameraSource === 'front' || /front|selfie/i.test(track.label);
        setMirrored(cameraMirrored.current);
        const supported = navigator.mediaDevices.getSupportedConstraints?.() as (MediaTrackSupportedConstraints & { zoom?: boolean }) | undefined;
        setCanRequestZoom(!!supported?.zoom || !!zoomRange(track));
        void navigator.mediaDevices.enumerateDevices().then(devices => {
          if (!cancelled) setCameraDevices(devices.filter(device => device.kind === 'videoinput' && device.deviceId));
        }).catch(() => {});
        if (widest) {
          const applied = await applyWidestZoom(track);
          if (cancelled) return;
          setZoomMessage(applied ? 'Using the widest zoom.' : 'Zoom out is unavailable on this camera. Try a wider lens.');
        }
        const { PoseLandmarker: Landmarker } = await import('@mediapipe/tasks-vision');
        if (cancelled) return;
        const loaded = await Landmarker.createFromOptions({ wasmLoaderPath: loaderUrl, wasmBinaryPath: wasmUrl }, {
          baseOptions: { modelAssetPath: modelUrl, delegate: 'CPU' },
          runningMode: 'VIDEO',
          numPoses: 1,
        });
        if (cancelled) {
          loaded.close();
          return;
        }
        model = loaded;
        setLoading(false);
        frame = requestAnimationFrame(drawFrame);
      } catch (error) {
        stop(error instanceof DOMException && error.name === 'NotAllowedError'
          ? 'Allow camera access in your browser to use live tracking.'
          : 'Camera tracking could not start on this browser.');
      }
    }

    void start();
    return () => {
      cancelled = true;
      document.removeEventListener('visibilitychange', onVisibilityChange);
      cancelAnimationFrame(frame);
      window.clearTimeout(staleTimer);
      context.clearRect(0, 0, canvas.width, canvas.height);
      stream?.getTracks().forEach(track => track.stop());
      video.srcObject = null;
      model?.close();
    };
  }, [cameraSource, enabled, onEnabledChange, widest]);

  const secureCamera = typeof window !== 'undefined' && window.isSecureContext && !!navigator.mediaDevices?.getUserMedia;
  const setupText = !secureCamera
    ? 'Open Companion using the HTTPS option in the Tonal’s Companion QR.'
    : weightEngaged ? 'Turn the weight off before setting up the camera.'
      : lowerBody ? 'Set the phone to your side and frame your whole body.' : 'Video stays on this phone.';
  const status = loading ? 'Starting camera…'
    : !poseInFrame ? lowerBody ? 'Show hip, knee and ankle' : 'Step into view'
      : !trackedByTrainer ? 'Live movement preview'
        : !trainerConnected ? 'Waiting for the trainer'
          : weightEngaged ? 'Tracking the set' : 'Ready for your next set';

  function switchCamera(enabled: boolean) {
    setMessage('');
    setPoseInFrame(false);
    setLoading(enabled);
    onEnabledChange(enabled);
  }

  if (!enabled) {
    return (
      <section className="flex items-center justify-between gap-3 rounded-2xl border border-[var(--border-subtle)] px-3 py-2">
        <div>
          <h3 className="flex items-center gap-2 text-sm font-extrabold">
            <Camera size={16} aria-hidden="true" style={{ color: 'var(--accent-ink)' }} /> Live Camera
          </h3>
          <p role="status" className="mt-0.5 text-xs opacity-80">{message || setupText}</p>
        </div>
        {secureCamera && <button type="button" disabled={weightEngaged}
          className="surface-card min-h-11 shrink-0 rounded-xl px-3 text-xs font-bold disabled:opacity-40"
          onClick={() => switchCamera(true)}>Turn on camera</button>}
      </section>
    );
  }

  return (
    <section aria-label="Live camera"
      className="relative isolate mx-auto w-full max-w-[25rem] overflow-hidden rounded-[1.4rem] border border-[#263848] bg-[#0a121d] text-[#f3f7fb]">
      <header className="flex min-h-12 items-center gap-1 pr-2.5">
        <details className="shrink-0">
          <summary aria-label="Camera options" title="Camera options"
            className="grid min-h-11 min-w-11 cursor-pointer list-none place-items-center text-[#b5d1e0] [&::-webkit-details-marker]:hidden">
            <Menu size={20} aria-hidden="true" />
          </summary>
          <div className="absolute inset-x-2 top-12 z-10 space-y-2 rounded-xl border border-[#355369] bg-[#0a121d] p-3 text-sm">
              <label className="block font-semibold">
                Camera lens
                <select
                  value={cameraSource}
                  disabled={loading}
                  className="mt-1 min-h-10 w-full rounded-lg bg-slate-800 px-2 disabled:opacity-50"
                  onChange={event => {
                    setLoading(true);
                    setPoseInFrame(false);
                    setZoomMessage('');
                    setWidest(false);
                    setCameraSource(event.target.value);
                  }}>
                  <option value="front">Front camera</option>
                  <option value="rear">Rear camera</option>
                  {cameraDevices.map((device, index) => (
                    <option key={device.deviceId} value={`device:${device.deviceId}`}>
                      {device.label || `Camera ${index + 1}`}
                    </option>
                  ))}
                </select>
              </label>
              {(canRequestZoom || widest) && (
                <button type="button" disabled={loading}
                  className="min-h-10 rounded-lg bg-slate-800 px-3 font-semibold disabled:opacity-50"
                  onClick={() => {
                    setLoading(true);
                    setPoseInFrame(false);
                    setZoomMessage('');
                    setWidest(!widest);
                  }}>
                  {widest ? 'Reset zoom' : 'Zoom out'}
                </button>
              )}
              <p role="status" className="text-xs text-slate-200">
                {zoomMessage || 'Choose an ultra-wide lens if your phone lists one.'}
              </p>
            {canShowOnTrainer && <button type="button" aria-pressed={showOnTrainer}
              className="min-h-11 w-full rounded-lg bg-slate-800 px-3 font-semibold disabled:opacity-50"
              disabled={loading && !showOnTrainer}
              onClick={event => {
                setShareError('');
                setShowOnTrainer(!showOnTrainer);
                event.currentTarget.closest('details')?.removeAttribute('open');
              }}>{showOnTrainer ? 'Stop showing on trainer' : 'Show on trainer'}</button>}
            <button type="button" className="min-h-11 w-full rounded-lg bg-slate-800 px-3 font-semibold"
              onClick={() => switchCamera(false)}>Stop camera</button>
          </div>
        </details>
        <h3 className="mr-auto truncate text-base font-extrabold min-[380px]:text-lg">Live Camera</h3>
        <span role="status" className="inline-flex shrink-0 items-center gap-1.5 rounded-full border border-emerald-500/45 bg-emerald-500/10 px-2.5 py-1 text-xs font-bold text-[#35efae]">
          <Video size={15} aria-hidden="true" /> {loading ? 'Starting' : 'Live'}
        </span>
      </header>
      <div className="relative mx-0.5 aspect-[4/5] min-h-56 overflow-hidden rounded-[0.8rem] bg-[#070e18]">
        <video ref={videoRef} className={`absolute inset-0 h-full w-full object-contain ${mirrored ? '-scale-x-100' : ''}`}
          muted playsInline aria-label="Camera framing preview" />
        <canvas ref={canvasRef} className={`pointer-events-none absolute inset-0 h-full w-full object-contain ${mirrored ? '-scale-x-100' : ''}`}
          aria-hidden="true" />
      </div>
      {(shareError || !poseInFrame) && <p role="status"
        className="px-3 pt-1.5 text-center text-xs text-[#b5d1e0]">
        {shareError || status}
      </p>}
      {trackedByTrainer && (
        <dl className={`mx-1.5 my-1.5 grid items-center divide-x divide-[#2c4a60] rounded-[0.9rem] border border-[#355b73] bg-[#0a1421]/95 py-1.5 ${cue ? 'grid-cols-[1fr_1fr_1.42fr]' : 'grid-cols-2'}`}>
          <div className="flex min-w-0 items-center justify-center gap-1 px-1.5">
            <Dumbbell size={20} className="hidden shrink-0 text-[#b5d1e0] min-[380px]:block" aria-hidden="true" />
            <div className="min-w-0 text-center">
              <dd className="whitespace-nowrap text-sm font-extrabold tabular-nums min-[380px]:text-base">{reps}</dd>
              <dt className="whitespace-nowrap text-[10px] font-semibold text-[#b5d1e0]">Reps</dt>
            </div>
          </div>
          <div className="flex min-w-0 items-center justify-center gap-1 px-1.5">
            <Timer size={20} className="hidden shrink-0 text-[#b5d1e0] min-[380px]:block" aria-hidden="true" />
            <div className="text-center">
              <dd className="whitespace-nowrap text-sm font-extrabold tabular-nums min-[380px]:text-base">{timing}</dd>
              <dt className="whitespace-nowrap text-[10px] font-semibold text-[#b5d1e0]" title="Time between rep completions">Per Rep</dt>
            </div>
          </div>
          {cue && <div className="flex min-w-0 flex-wrap items-center justify-center gap-x-1.5 gap-y-0.5 px-1.5" role="status">
            <dt className="flex items-center gap-1 text-[11px] font-bold">
              <BicepsFlexed size={16} className="hidden text-sky-400 min-[380px]:block" aria-hidden="true" />{joint}
            </dt>
            <dd className={`flex items-center gap-0.5 rounded-full border px-1.5 py-0.5 text-[10px] font-bold ${cue === 'Similar' ? 'border-emerald-500/45 bg-emerald-500/10 text-[#35efae]' : 'border-sky-400/40 bg-sky-500/10 text-sky-200'}`}>
              {cue === 'Similar' && <CircleCheck size={11} aria-hidden="true" />}{cue}
            </dd>
          </div>}
        </dl>
      )}
    </section>
  );
}
