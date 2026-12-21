type CameraConstraints = MediaTrackConstraints & {
  resizeMode?: ConstrainDOMString;
  zoom?: boolean;
};

export function cameraConstraints(source: string, widest: boolean): CameraConstraints {
  return {
    ...(source.startsWith('device:')
      ? { deviceId: { exact: source.slice('device:'.length) } }
      : { facingMode: { ideal: source === 'rear' ? 'environment' : 'user' } }),
    width: { ideal: 640 },
    resizeMode: { ideal: 'none' },
    ...(widest ? { zoom: true } : {}),
  };
}

export function zoomRange(track: MediaStreamTrack): DoubleRange | undefined {
  const capabilities = track.getCapabilities?.() as (MediaTrackCapabilities & { zoom?: DoubleRange }) | undefined;
  return capabilities?.zoom;
}

export async function applyWidestZoom(track: MediaStreamTrack): Promise<boolean> {
  const range = zoomRange(track);
  if (range?.min === undefined || range.max === undefined || range.max <= range.min) return false;
  const widest: MediaTrackConstraintSet & { zoom: number } = { zoom: range.min };
  try {
    await track.applyConstraints({ advanced: [widest] });
    const applied = track.getSettings().zoom;
    return applied !== undefined && Math.abs(applied - range.min) < 0.01;
  } catch {
    return false;
  }
}
