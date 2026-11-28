import { AccessoryType } from '../types';

/** Attachments the lifter can select on the Kiosk's attachment row (BODYWEIGHT is not one). */
export const ATTACHMENT_BUTTONS: AccessoryType[] = ['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS'];

/**
 * Display text for an accessory value: underscores become spaces ("ANKLE STRAPS"). `short` gives
 * the text for the narrow attachment buttons ("STRAPS").
 */
export function accessoryLabel(acc: string, opts: { short?: boolean } = {}): string {
  if (opts.short && acc === 'ANKLE_STRAPS') return 'STRAPS';
  return acc.replace(/_/g, ' ');
}
