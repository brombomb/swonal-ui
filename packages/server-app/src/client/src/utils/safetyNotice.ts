import { isBarTilt, SafetyEvent } from '../types';

/** The cutout shown once [event] comes in: a bar tilt never replaces one that still has to be acknowledged. */
export const shownCutout = (shown: SafetyEvent | null, event: SafetyEvent): SafetyEvent =>
  shown && isBarTilt(event) && !isBarTilt(shown) ? shown : event;

/** The cutout shown once the weight is back on: a bar tilt is over, any other still has to be acknowledged. */
export const withoutBarTilt = (shown: SafetyEvent | null): SafetyEvent | null => (isBarTilt(shown) ? null : shown);
