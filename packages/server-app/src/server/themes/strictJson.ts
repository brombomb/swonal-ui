/**
 * Strict JSON (RFC 8259) for theme pack files, the TypeScript twin of the kiosk's `StrictJson.kt`,
 * so the home server and the kiosk accept exactly the same files and read them the same way.
 *
 * Whitespace is space, tab, line feed and carriage return; no comments or trailing commas; strings
 * without raw control characters and only the standard escapes; numbers as
 * `-?(0|[1-9][0-9]*)(.[0-9]+)?([eE][+-]?[0-9]+)?`, kept as written (so `1.0` and `1` stay apart, as
 * the kiosk's reader keeps them); nesting at most MAX_DEPTH deep; nothing after the value. A repeated
 * key keeps its first position and its last value (as kotlinx and `JSON.parse` do). Objects are Maps,
 * so a key like `__proto__` or `constructor` is just a key.
 */

export const MAX_DEPTH = 32;

export type JsonValue =
  | { kind: 'object'; entries: Map<string, JsonValue> }
  | { kind: 'array'; items: JsonValue[] }
  | { kind: 'string'; value: string }
  | { kind: 'number'; literal: string }
  | { kind: 'boolean'; value: boolean }
  | { kind: 'null' };

class Invalid extends Error {}

/** The value [text] holds, or null when it isn't strict JSON. */
export function parseStrictJson(text: string): JsonValue | null {
  let i = 0;
  const s = text;
  const fail = (): never => {
    throw new Invalid();
  };
  const skipWs = () => {
    while (i < s.length) {
      const c = s[i];
      if (c === ' ' || c === '\t' || c === '\n' || c === '\r') i++;
      else break;
    }
  };
  const isDigit = (c: string | undefined) => c !== undefined && c >= '0' && c <= '9';
  const isHex = (c: string | undefined) =>
    c !== undefined && ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'));

  const parseString = (): string => {
    i++; // opening quote
    let out = '';
    while (i < s.length) {
      const c = s[i];
      const code = c.charCodeAt(0);
      if (c === '"') {
        i++;
        return out;
      }
      if (code < 0x20) fail();
      if (c === '\\') {
        const e = s[i + 1];
        switch (e) {
          case '"':
            out += '"';
            break;
          case '\\':
            out += '\\';
            break;
          case '/':
            out += '/';
            break;
          case 'b':
            out += '\b';
            break;
          case 'f':
            out += '\f';
            break;
          case 'n':
            out += '\n';
            break;
          case 'r':
            out += '\r';
            break;
          case 't':
            out += '\t';
            break;
          case 'u': {
            for (let k = i + 2; k < i + 6; k++) if (!isHex(s[k])) fail();
            out += String.fromCharCode(parseInt(s.slice(i + 2, i + 6), 16));
            i += 6;
            continue;
          }
          default:
            fail();
        }
        i += 2;
        continue;
      }
      out += c;
      i++;
    }
    return fail();
  };

  const parseNumber = (): string => {
    const start = i;
    if (s[i] === '-') i++;
    if (s[i] === '0') i++;
    else if (s[i] !== undefined && s[i] >= '1' && s[i] <= '9') while (isDigit(s[i])) i++;
    else fail();
    if (s[i] === '.') {
      i++;
      if (!isDigit(s[i])) fail();
      while (isDigit(s[i])) i++;
    }
    if (s[i] === 'e' || s[i] === 'E') {
      i++;
      if (s[i] === '+' || s[i] === '-') i++;
      if (!isDigit(s[i])) fail();
      while (isDigit(s[i])) i++;
    }
    return s.slice(start, i);
  };

  const word = (w: string) => {
    if (!s.startsWith(w, i)) fail();
    i += w.length;
  };

  const parseValue = (depth: number): JsonValue => {
    if (i >= s.length) fail();
    const c = s[i];
    if (c === '{') {
      if (depth > MAX_DEPTH) fail();
      i++;
      const entries = new Map<string, JsonValue>();
      skipWs();
      if (s[i] === '}') {
        i++;
        return { kind: 'object', entries };
      }
      for (;;) {
        skipWs();
        if (s[i] !== '"') fail();
        const key = parseString();
        skipWs();
        if (s[i] !== ':') fail();
        i++;
        skipWs();
        entries.set(key, parseValue(depth + 1));
        skipWs();
        if (s[i] === ',') i++;
        else if (s[i] === '}') {
          i++;
          return { kind: 'object', entries };
        } else fail();
      }
    }
    if (c === '[') {
      if (depth > MAX_DEPTH) fail();
      i++;
      const items: JsonValue[] = [];
      skipWs();
      if (s[i] === ']') {
        i++;
        return { kind: 'array', items };
      }
      for (;;) {
        skipWs();
        items.push(parseValue(depth + 1));
        skipWs();
        if (s[i] === ',') i++;
        else if (s[i] === ']') {
          i++;
          return { kind: 'array', items };
        } else fail();
      }
    }
    if (c === '"') return { kind: 'string', value: parseString() };
    if (c === 't') {
      word('true');
      return { kind: 'boolean', value: true };
    }
    if (c === 'f') {
      word('false');
      return { kind: 'boolean', value: false };
    }
    if (c === 'n') {
      word('null');
      return { kind: 'null' };
    }
    return { kind: 'number', literal: parseNumber() };
  };

  try {
    skipWs();
    const value = parseValue(1);
    skipWs();
    return i === s.length ? value : null;
  } catch (err) {
    if (err instanceof Invalid || err instanceof RangeError) return null;
    throw err;
  }
}

const HEX = '0123456789abcdef';

/** Quoted, escaping only `"`, `\` and control characters below U+0020 (as the kiosk writes them). */
export function quoteJsonString(value: string): string {
  let out = '"';
  for (let k = 0; k < value.length; k++) {
    const c = value[k];
    const code = value.charCodeAt(k);
    if (c === '"') out += '\\"';
    else if (c === '\\') out += '\\\\';
    else if (c === '\b') out += '\\b';
    else if (c === '\t') out += '\\t';
    else if (c === '\n') out += '\\n';
    else if (c === '\f') out += '\\f';
    else if (c === '\r') out += '\\r';
    else if (code < 0x20) out += '\\u00' + HEX[code >> 4] + HEX[code & 0xf];
    else out += c;
  }
  return out + '"';
}

/** Default string order: UTF-16 code units, the same as Kotlin's String.compareTo. */
function compareUtf16(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

/**
 * The canonical form the theme library compares (the kiosk's `StrictJson.canonical`): compact, keys
 * sorted by UTF-16 code units, numbers as written, strings escaped only where JSON requires it.
 */
export function canonicalJson(value: JsonValue): string {
  switch (value.kind) {
    case 'object':
      return (
        '{' +
        [...value.entries.keys()]
          .sort(compareUtf16)
          .map((k) => quoteJsonString(k) + ':' + canonicalJson(value.entries.get(k)!))
          .join(',') +
        '}'
      );
    case 'array':
      return '[' + value.items.map(canonicalJson).join(',') + ']';
    case 'string':
      return quoteJsonString(value.value);
    case 'number':
      return value.literal;
    case 'boolean':
      return value.value ? 'true' : 'false';
    case 'null':
      return 'null';
  }
}

/** A plain integer literal (`3`, not `3.0` or `3e0`) as a number when it fits a 32-bit Int, else null. */
export function plainInt(literal: string): number | null {
  if (!/^-?(?:0|[1-9][0-9]*)$/.test(literal)) return null;
  if (literal.replace('-', '').length > 10) return null;
  const n = Number(literal);
  if (n < -2147483648 || n > 2147483647) return null;
  return n === 0 ? 0 : n; // "-0" is 0, as in Kotlin
}

/** Whether [text] holds a high surrogate not followed by a low one, or a low one not after a high one. */
export function hasLoneSurrogateText(text: string): boolean {
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (c >= 0xd800 && c <= 0xdbff) {
      const next = text.charCodeAt(i + 1);
      if (!(next >= 0xdc00 && next <= 0xdfff)) return true;
      i++;
    } else if (c >= 0xdc00 && c <= 0xdfff) return true;
  }
  return false;
}

/** Whether any key or string anywhere in [value] holds a lone surrogate (escapes decoded). */
export function hasLoneSurrogate(value: JsonValue): boolean {
  switch (value.kind) {
    case 'object':
      for (const [k, v] of value.entries) if (hasLoneSurrogateText(k) || hasLoneSurrogate(v)) return true;
      return false;
    case 'array':
      return value.items.some(hasLoneSurrogate);
    case 'string':
      return hasLoneSurrogateText(value.value);
    default:
      return false;
  }
}
