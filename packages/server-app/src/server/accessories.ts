import { z } from 'zod';

/**
 * Accessories the server accepts for an exercise. This is what the lifter selects in the app;
 * the Tonal does not detect attachments. The daemon keeps its own list (VALID_ACCESSORIES in
 * packages/tonal-daemon/src/motor_bridge.py) and the client its own (AccessoryType).
 */
export const ACCESSORIES = ['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS', 'BODYWEIGHT'] as const;

export const AccessorySchema = z.enum(ACCESSORIES);
