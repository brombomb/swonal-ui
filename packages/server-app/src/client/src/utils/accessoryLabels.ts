import { AccessoryType } from '../types';

/** Attachments the lifter can select on the Kiosk's attachment row (BODYWEIGHT is not one). */
export const ATTACHMENT_BUTTONS: AccessoryType[] = ['BAR', 'HANDLES', 'ROPE', 'ANKLE_STRAPS', 'PILATES_LOOPS'];

/**
 * Display text for an accessory value: underscores become spaces ("ANKLE STRAPS", "PILATES LOOPS").
 * `short` gives the text for the narrow attachment buttons ("STRAPS", "LOOPS").
 */
export function accessoryLabel(acc: string, opts: { short?: boolean } = {}): string {
  if (opts.short && acc === 'ANKLE_STRAPS') return 'STRAPS';
  if (opts.short && acc === 'PILATES_LOOPS') return 'LOOPS';
  return acc.replace(/_/g, ' ');
}
