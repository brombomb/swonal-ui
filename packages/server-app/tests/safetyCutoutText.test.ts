import { describe, expect, it } from 'vitest';
import { safetyCutoutText } from '../src/client/src/utils/safetyCutoutText';

describe('safetyCutoutText', () => {
  it('says the motor board turning the weight off in plain words', () => {
    expect(safetyCutoutText({ reason: 'MOTOR_BOARD_WEIGHT_OFF' })).toEqual({
      title: 'The motor turned the weight off',
      body: 'It let go by itself. Let the cable in, then turn the weight on again.',
    });
  });

  it('says why the motor let go in Burnout', () => {
    const reason = 'MOTOR_BOARD_WEIGHT_OFF';
    for (const profileMode of ['burnout', 'eccentric+burnout']) {
      expect(safetyCutoutText({ reason, profileMode }).body).toBe(
        'In Burnout, this happens when the handles nearly stop near the bottom of a rep. Let the cable in, then turn the weight on again.',
      );
    }
    expect(safetyCutoutText({ reason, profileMode: 'standard' }).body).toContain('It let go by itself.');
  });

  it('keeps the reason and text of every other cutout', () => {
    expect(safetyCutoutText({ reason: 'BAR_TILT', delta: 12.3 })).toEqual({
      title: 'SAFETY CUTOUT TRIGGERED: BAR_TILT',
      body: 'Resistance safely disabled (Bar cable imbalance Δ 12.3). Level the bar before re-engaging weight.',
    });
    expect(safetyCutoutText({ reason: 'HEARTBEAT_LOST' }).body).toBe(
      'Resistance safely disabled. Level the bar before re-engaging weight.',
    );
  });
});
