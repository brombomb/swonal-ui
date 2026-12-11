import { expect, it, vi } from 'vitest';
import { applyWidestZoom, cameraConstraints } from '../src/client/src/utils/poseCamera';

it('requests the whole camera image and selects a named lens without forcing an aspect ratio', () => {
  expect(cameraConstraints('front', false)).toEqual({
    facingMode: { ideal: 'user' },
    width: { ideal: 640 },
    resizeMode: { ideal: 'none' },
  });
  expect(cameraConstraints('device:wide-lens', true)).toMatchObject({
    deviceId: { exact: 'wide-lens' },
    zoom: true,
  });
});

it('uses the minimum available zoom and verifies that the camera accepted it', async () => {
  const applyConstraints = vi.fn().mockResolvedValue(undefined);
  const track = {
    getCapabilities: () => ({ zoom: { min: 0.5, max: 2 } }),
    getSettings: vi.fn().mockReturnValue({ zoom: 0.5 }),
    applyConstraints,
  };
  expect(await applyWidestZoom(track as unknown as MediaStreamTrack)).toBe(true);
  expect(applyConstraints).toHaveBeenCalledWith({ advanced: [{ zoom: 0.5 }] });
  track.getSettings.mockReturnValue({ zoom: 1 });
  expect(await applyWidestZoom(track as unknown as MediaStreamTrack)).toBe(false);
});

it('keeps using an ordinary camera if its zoom is fixed or permission is denied', async () => {
  const applyConstraints = vi.fn().mockRejectedValue(new Error('zoom denied'));
  const track = {
    getCapabilities: vi.fn().mockReturnValue({ zoom: { min: 1, max: 1 } }),
    applyConstraints,
  };
  expect(await applyWidestZoom(track as unknown as MediaStreamTrack)).toBe(false);
  expect(applyConstraints).not.toHaveBeenCalled();
  track.getCapabilities.mockReturnValue({ zoom: { min: 0.5, max: 2 } });
  expect(await applyWidestZoom(track as unknown as MediaStreamTrack)).toBe(false);
});
