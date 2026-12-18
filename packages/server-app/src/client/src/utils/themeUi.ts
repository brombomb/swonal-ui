/**
 * Browser-side helpers of the Themes page, kept out of the component so tests can run them without
 * a DOM: the debounced live check, the upload size cap and copying with fallbacks.
 */
import { MAX_BYTES } from '../../../server/themes/themePackConstants';
import type { ValidateResult } from './themeLibraryApi';

export const VALIDATE_DELAY_MS = 450;

/**
 * Checks text [delayMs] after the last change. A reply for text that has been changed since (or
 * after cancel) is dropped, so a slow answer can never overwrite the check of newer text.
 */
export function createLiveValidator(
  validate: (text: string) => Promise<ValidateResult>,
  onResult: (text: string, result: ValidateResult) => void,
  delayMs = VALIDATE_DELAY_MS
) {
  let seq = 0;
  let timer: ReturnType<typeof setTimeout> | null = null;
  const cancel = () => {
    seq++;
    if (timer !== null) clearTimeout(timer);
    timer = null;
  };
  return {
    schedule(text: string) {
      cancel();
      const mine = seq;
      timer = setTimeout(() => {
        timer = null;
        void validate(text).then((result) => {
          if (mine === seq) onResult(text, result);
        });
      }, delayMs);
    },
    cancel,
  };
}

/** A file this much larger than a theme can be isn't read at all. */
export const MAX_UPLOAD_BYTES = MAX_BYTES * 4;

export type UploadResult = { ok: true; text: string } | { ok: false; message: string };

/** The text of an uploaded file, unless it's far too big to be a theme. */
export async function readUpload(file: { name: string; size: number; text(): Promise<string> }): Promise<UploadResult> {
  if (file.size > MAX_UPLOAD_BYTES) {
    return { ok: false, message: `"${file.name}" is too big to be a theme (a theme is at most 64 KiB).` };
  }
  try {
    return { ok: true, text: await file.text() };
  } catch {
    return { ok: false, message: `"${file.name}" couldn't be read.` };
  }
}

export interface ClipboardEnv {
  isSecureContext: boolean;
  clipboard?: { writeText(text: string): Promise<void> } | null;
  document?: Pick<Document, 'createElement' | 'execCommand'> & { body: Pick<HTMLElement, 'appendChild' | 'removeChild'> };
}

function browserEnv(): ClipboardEnv {
  return {
    isSecureContext: typeof window !== 'undefined' && window.isSecureContext,
    clipboard: typeof navigator !== 'undefined' ? navigator.clipboard : null,
    document: typeof document !== 'undefined' ? document : undefined,
  };
}

/**
 * Copies [text]: the Clipboard API where the page is a secure context (HTTPS or localhost), else a
 * hidden text box and execCommand('copy') (the Companion is usually plain HTTP on the LAN). False
 * when neither works; the page then shows the text to copy by hand.
 */
export async function copyToClipboard(text: string, env: ClipboardEnv = browserEnv()): Promise<boolean> {
  try {
    if (env.isSecureContext && env.clipboard) {
      await env.clipboard.writeText(text);
      return true;
    }
  } catch {
    // fall back below
  }
  const doc = env.document;
  if (!doc) return false;
  let area: HTMLTextAreaElement | null = null;
  try {
    area = doc.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '0';
    area.style.opacity = '0';
    doc.body.appendChild(area);
    area.select();
    // iOS Safari selects a read-only text box only with an explicit range.
    area.setSelectionRange?.(0, text.length);
    return doc.execCommand('copy');
  } catch {
    return false;
  } finally {
    // Never leave the hidden text box in the page, even when the copy throws.
    if (area?.parentNode) area.parentNode.removeChild(area);
  }
}
