import { createHash } from 'node:crypto';
// Match java.util.UUID.nameUUIDFromBytes, including its version and variant bits.
export function stableId(value: string) {
  const bytes = createHash('md5').update(value, 'utf8').digest();
  bytes[6] = (bytes[6] & 15) | 48;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = bytes.toString('hex');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}
