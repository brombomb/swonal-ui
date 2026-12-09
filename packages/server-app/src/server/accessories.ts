import { z } from 'zod';

/**
 * Accessories the server accepts for an exercise. This is what the lifter selects in the app;
 * the Tonal does not detect attachments. The daemon keeps its own list (VALID_ACCESSORIES in
 * packages/tonal-daemon/src/motor_bridge.py) and the client its own (AccessoryType).
 */
export const ACCESSORIES = ['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS', 'BODYWEIGHT'] as const;

export const AccessorySchema = z.enum(ACCESSORIES);

export type Accessory = z.infer<typeof AccessorySchema>;

/**
 * The attachment an `expect_accessory` message declares, normalized as the daemon normalizes it (trimmed, upper
 * case): an accessory from [ACCESSORIES], or null to clear the declaration. Undefined when the message has no
 * `accessory` field or names no known attachment, so the server refuses it instead of forwarding it.
 */
export function expectedAccessoryOf(msg: Record<string, unknown>): Accessory | null | undefined {
  if (!('accessory' in msg)) return undefined;
  const raw = msg.accessory;
  if (raw === null) return null;
  if (typeof raw !== 'string') return undefined;
  const parsed = AccessorySchema.safeParse(raw.trim().toUpperCase());
  return parsed.success ? parsed.data : undefined;
}
