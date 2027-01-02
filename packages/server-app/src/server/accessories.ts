import { z } from 'zod';

/**
 * Accessories the server accepts for an exercise. This is what the lifter selects in the app;
 * the Tonal does not detect attachments. The daemon keeps its own list (VALID_ACCESSORIES in
 * packages/tonal-daemon/src/motor_bridge.py) and the client its own (AccessoryType).
 */
export const ACCESSORIES = ['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS', 'PILATES_LOOPS', 'BODYWEIGHT'] as const;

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

/**
 * The owner id an `expect_accessory` message names (`owner`, the web client's id for the declaration it makes or
 * clears), or '' when it names none or one that isn't a short string.
 */
export function declarationOwnerOf(msg: Record<string, unknown>): string {
  return typeof msg.owner === 'string' && msg.owner.length <= 64 ? msg.owner : '';
}

/**
 * The request id an `expect_accessory` clear names (`request`, the web client's id for that one clear, which a
 * `NOT_OWNER` refusal echoes so the client drops only the clear it answers), or '' when it names none or one that
 * isn't a short string.
 */
export function declarationRequestOf(msg: Record<string, unknown>): string {
  return typeof msg.request === 'string' && msg.request.length <= 64 ? msg.request : '';
}
