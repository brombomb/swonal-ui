import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Check,
  Copy,
  CopyPlus,
  Download,
  Eye,
  Moon,
  Palette,
  Pencil,
  Plus,
  RefreshCw,
  Save,
  Sparkles,
  Sun,
  Trash2,
  Upload,
  X,
} from 'lucide-react';
import { accentAdvice } from '../../../server/themes/themePackCodec';
import { ACCENT_SWATCHES } from '../../../server/themes/themePackConstants';
import {
  bumpVersionText,
  cornersLabel,
  defaultCopyName,
  deleteTheme,
  duplicateAsNew,
  errorHint,
  fontLabel,
  idFromName,
  listThemes,
  nextVersion,
  readableFailures,
  saveOutcomeMessage,
  saveThemeText,
  SaveOutcome,
  stripCodeFence,
  ThemeLibraryListing,
  themeFileName,
  validateThemeText,
  ValidateResult,
} from '../utils/themeLibraryApi';
import { builtInEntries, libraryEntries, takenIds, ThemeEntry } from '../utils/themeEntries';
import { AI_PROMPT, BUILT_IN_TEXTS, COLOR_KEY_DESCRIPTIONS } from '../utils/themeAssets';
import { asThemePack, previewPackFromText, swatchStrip } from '../utils/themePreview';
import { ThemePreview } from './ThemePreview';
import { copyToClipboard, createLiveValidator, readUpload } from '../utils/themeUi';

/**
 * Settings → Profiles → Themes: the household theme library. List the built-ins and the library, check a
 * theme while it's typed (POST /api/themes/validate), save it (PUT), preview it, export it, start a
 * new one from a copy, delete one, and copy a prompt for an AI chat. Served by the home server and
 * by a kiosk's embedded server alike; a kiosk following a home server answers 409 server_managed.
 */
interface ThemesPanelProps {
  /** Bumped on every `themes_updated` broadcast. */
  themesRevision: number;
  /** The active lifter's accent and mode, for the preview's defaults. */
  accentColor?: string | null;
  themeMode?: string | null;
  /** Text color on the accent (near-black or white), for the Save button. */
  accentTextColor: string;
}

type Selection = { kind: 'editor' } | { kind: 'entry'; key: string };

function downloadText(fileName: string, text: string) {
  const url = URL.createObjectURL(new Blob([text], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

const AUTHOR_STORAGE_KEY = 'swonal.themeAuthor';

/** The author typed the last time a theme was duplicated on this device, or ''. */
function readSavedAuthor(): string {
  try {
    return window.localStorage?.getItem(AUTHOR_STORAGE_KEY) ?? '';
  } catch {
    return '';
  }
}

function saveAuthor(author: string) {
  try {
    window.localStorage?.setItem(AUTHOR_STORAGE_KEY, author);
  } catch {
    // private browsing or storage off: nothing to remember
  }
}

const pill = 'elevated-pill px-3 py-2 rounded-xl text-xs font-bold inline-flex items-center gap-1.5 hover:opacity-90 disabled:opacity-50';
const smallPill = 'elevated-pill px-2.5 py-1.5 rounded-lg text-[11px] font-bold inline-flex items-center gap-1 hover:opacity-90 disabled:opacity-50';

export const ThemesPanel: React.FC<ThemesPanelProps> = ({ themesRevision, accentColor, themeMode, accentTextColor }) => {
  const [listing, setListing] = useState<ThemeLibraryListing | null>(null);
  const [listError, setListError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  const [editorOpen, setEditorOpen] = useState(false);
  const [text, setText] = useState('');
  const [fenceNote, setFenceNote] = useState(false);
  const [validation, setValidation] = useState<{ text: string; result: ValidateResult } | null>(null);
  const [validating, setValidating] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveOutcome, setSaveOutcome] = useState<Exclude<SaveOutcome, { kind: 'saved' }> | null>(null);

  const [selection, setSelection] = useState<Selection>({ kind: 'entry', key: 'builtin:classic' });
  const [previewDark, setPreviewDark] = useState(themeMode !== 'light');
  const swatchHexes = ACCENT_SWATCHES.map((s) => s.hex.toUpperCase());
  const ownAccent = (accentColor ?? '').toUpperCase();
  const ownAccentIsCustom = /^#[0-9A-F]{6}$/.test(ownAccent) && !swatchHexes.includes(ownAccent);
  const [accentHex, setAccentHex] = useState(() => (/^#[0-9A-F]{6}$/.test(ownAccent) ? ownAccent : ACCENT_SWATCHES[0].hex));
  const [showLocked, setShowLocked] = useState(true);

  const [notice, setNotice] = useState<{ text: string; tone: 'ok' | 'error' } | null>(null);
  const [manualCopy, setManualCopy] = useState<{ label: string; text: string } | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  // Duplicate asks for the copy's name (and, optionally, who made it) before opening the editor.
  const [dupFrom, setDupFrom] = useState<ThemeEntry | null>(null);
  const [dupName, setDupName] = useState('');
  const [dupAuthor, setDupAuthor] = useState('');
  const dupNameRef = useRef<HTMLInputElement>(null);

  const editorRef = useRef<HTMLTextAreaElement>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const validatorRef = useRef<ReturnType<typeof createLiveValidator> | null>(null);
  if (validatorRef.current === null) {
    validatorRef.current = createLiveValidator(
      (t) => validateThemeText(t),
      (t, result) => {
        setValidation({ text: t, result });
        setValidating(false);
      }
    );
  }

  // Only the latest list request is shown: one started before a save can answer after a later one.
  const refreshSeqRef = useRef(0);
  const refresh = useCallback(async () => {
    const seq = ++refreshSeqRef.current;
    setLoading(true);
    try {
      const next = await listThemes();
      if (seq !== refreshSeqRef.current) return;
      setListing(next);
      setListError(null);
    } catch (err) {
      if (seq !== refreshSeqRef.current) return;
      setListError(err instanceof Error ? err.message : String(err));
    } finally {
      if (seq === refreshSeqRef.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh, themesRevision]);

  // Live check, debounced; a reply for text that has changed since is dropped (createLiveValidator).
  useEffect(() => {
    const validator = validatorRef.current!;
    if (!editorOpen || !text.trim()) {
      validator.cancel();
      setValidation(null);
      setValidating(false);
      return;
    }
    setValidating(true);
    validator.schedule(text);
  }, [text, editorOpen]);

  useEffect(() => () => validatorRef.current?.cancel(), []);

  const builtIns = useMemo(() => builtInEntries(BUILT_IN_TEXTS), []);
  const library = useMemo(() => libraryEntries(listing), [listing]);
  const allEntries = useMemo(() => [...builtIns, ...library], [builtIns, library]);
  const maxThemes = listing?.maxThemes ?? 24;

  const editorPack = useMemo(() => (editorOpen ? previewPackFromText(text) : null), [editorOpen, text]);
  const selectedEntry = selection.kind === 'entry' ? allEntries.find((e) => e.key === selection.key) ?? null : null;
  const previewPack = selection.kind === 'editor' ? editorPack : selectedEntry?.pack ?? null;
  const previewName = selection.kind === 'editor' ? editorPack?.name || 'The theme in the editor' : selectedEntry?.name ?? '';

  const advice = useMemo(() => {
    if (!previewPack || !ownAccentIsCustom || accentHex !== ownAccent) return [];
    if (!previewDark && !previewPack.light) return [];
    return readableFailures(accentAdvice(asThemePack(previewPack), previewDark, accentHex));
  }, [previewPack, ownAccentIsCustom, accentHex, ownAccent, previewDark]);

  const say = (t: string, tone: 'ok' | 'error' = 'ok') => setNotice({ text: t, tone });
  const activeToggle: React.CSSProperties = { backgroundColor: 'var(--accent-primary)', color: accentTextColor, borderColor: 'transparent' };

  const copy = async (key: string, label: string, value: string) => {
    if (await copyToClipboard(value)) {
      setCopiedKey(key);
      setTimeout(() => setCopiedKey((k) => (k === key ? null : k)), 2000);
      say(`${label} copied.`);
    } else {
      setManualCopy({ label, text: value });
    }
  };

  const openEditor = (initial: string, focus = true) => {
    setText(initial);
    setFenceNote(false);
    setValidation(null);
    setSaveOutcome(null);
    setEditorOpen(true);
    setSelection({ kind: 'editor' });
    if (focus) setTimeout(() => editorRef.current?.focus(), 0);
  };

  const closeEditor = () => {
    setEditorOpen(false);
    setSaveOutcome(null);
    setValidation(null);
    if (selection.kind === 'editor') setSelection({ kind: 'entry', key: 'builtin:classic' });
  };

  const changeText = (value: string) => {
    const inner = stripCodeFence(value);
    if (inner !== null) {
      setText(inner);
      setFenceNote(true);
    } else {
      setText(value);
      setFenceNote(false);
    }
    setSaveOutcome(null);
  };

  const onUpload = async (file: File | undefined) => {
    if (!file) return;
    const upload = await readUpload(file);
    if (upload.ok) openEditor(upload.text);
    else say(upload.message, 'error');
  };

  // While saving, the editor is read-only and Close, New, Upload, Edit, Duplicate and Create copy are
  // off, so the outcome (closing the editor, or a conflict's "Save as version N+1") is for the text sent.
  const save = async (value: string) => {
    setSaving(true);
    setSaveOutcome(null);
    const outcome = await saveThemeText(value);
    setSaving(false);
    if (outcome.kind === 'saved') {
      const t = outcome.theme;
      say(
        outcome.changed
          ? `Saved "${t.name}" (version ${t.version}). Your Tonal lists it in Settings → Profiles within a few seconds.`
          : `"${t.name}" version ${t.version} is already in the library, unchanged.`
      );
      setEditorOpen(false);
      setValidation(null);
      setSelection({ kind: 'entry', key: `library:${t.id}` });
      await refresh();
      return;
    }
    setSaveOutcome(outcome);
  };

  const saveAsNextVersion = async () => {
    if (saveOutcome?.kind !== 'conflict') return;
    const version = nextVersion(saveOutcome.storedVersion);
    if (version === null) return;
    const next = bumpVersionText(text, version);
    setText(next);
    await save(next);
  };

  const remove = async (entry: ThemeEntry) => {
    const ok = window.confirm(
      `Delete "${entry.name}"?\n\nLifters who picked it will see Classic until a theme with the id "${entry.id}" is uploaded again with a version above ${entry.version ?? 1}. Their choice is kept.`
    );
    if (!ok) return;
    const outcome = await deleteTheme(entry.id);
    if (outcome.kind === 'deleted' || outcome.kind === 'missing') {
      say(`Deleted "${entry.name}".`);
      if (selection.kind === 'entry' && selection.key === entry.key) setSelection({ kind: 'entry', key: 'builtin:classic' });
      await refresh();
    } else if (outcome.kind === 'server_managed') {
      say(saveOutcomeMessage({ kind: 'server_managed', message: outcome.message }), 'error');
    } else {
      say(outcome.message, 'error');
    }
  };

  const duplicate = (entry: ThemeEntry) => {
    setDupFrom(entry);
    setDupName(defaultCopyName(entry.name));
    setDupAuthor(readSavedAuthor());
    setTimeout(() => {
      dupNameRef.current?.focus();
      dupNameRef.current?.select();
      dupNameRef.current?.scrollIntoView?.({ block: 'center' });
    }, 0);
  };

  const createDuplicate = () => {
    if (!dupFrom) return;
    const name = dupName.trim();
    if (!name) {
      dupNameRef.current?.focus();
      return;
    }
    try {
      const copyText = duplicateAsNew(dupFrom.text, takenIds(listing), { name, author: dupAuthor });
      const author = dupAuthor.trim();
      if (author) saveAuthor(author);
      openEditor(copyText);
      say(`"${name}" is in the editor as a new theme, copied from "${dupFrom.name}". Change its colors, then Save.`);
      setDupFrom(null);
    } catch {
      say(`"${dupFrom.name}" isn't readable JSON, so it can't be copied.`, 'error');
      setDupFrom(null);
    }
  };

  const select = (entry: ThemeEntry) => {
    setSelection({ kind: 'entry', key: entry.key });
    say(`Previewing "${entry.name}".`);
  };

  const current = validation && validation.text === text ? validation.result : null;
  const canSave = editorOpen && !!current?.ok && !validating && !saving;
  const failures = current && !current.ok ? readableFailures(current.reasons.length > 0 ? current.reasons : current.error ? [current.error] : []) : [];
  const liveCount = library.length;
  const problemCount = current && !current.ok ? Math.max(1, current.reasons.length) : 0;
  // One short line for screen readers (the editor's description and a polite live region); the
  // full list stays on screen.
  const checkSummary = saveOutcome
    ? saveOutcomeMessage(saveOutcome)
    : !text.trim()
    ? 'Paste or type a theme; it is checked as you type.'
    : validating || !current
      ? 'Checking…'
      : current.ok
        ? `Ready to save: "${current.theme?.name}", version ${current.theme?.version}.${current.warnings.length ? ` ${current.warnings.length} warning${current.warnings.length === 1 ? '' : 's'}.` : ''}`
        : current.unreachable
          ? current.error ?? 'The check did not run.'
          : `Not accepted yet: ${problemCount} problem${problemCount === 1 ? '' : 's'}, listed after the editor.`;

  return (
    <div className="space-y-6">
      {/* Header, actions and the list */}
      <section className="surface-card rounded-3xl p-6 space-y-4" aria-labelledby="themes-heading">
        <div className="flex items-start gap-2.5">
          <Palette size={22} style={{ color: 'var(--accent-primary)' }} className="shrink-0 mt-0.5" />
          <div className="min-w-0">
            <h2 id="themes-heading" className="text-xl font-black">
              Themes
            </h2>
            <p className="text-xs opacity-70">
              Theme packs change the kiosk&apos;s colors, font and corners. Each lifter picks one on the Tonal in Settings → Profiles. Add your
              own here: paste or upload a theme, or ask an AI chat to make one.
            </p>
          </div>
        </div>

        <div className="flex flex-wrap gap-2">
          <button type="button" className={pill} onClick={() => openEditor('')} disabled={saving}>
            <Plus size={14} />
            <span>New theme</span>
          </button>
          <button type="button" className={pill} onClick={() => fileRef.current?.click()} disabled={saving}>
            <Upload size={14} />
            <span>Upload .json</span>
          </button>
          <input
            ref={fileRef}
            type="file"
            accept=".json,application/json"
            className="sr-only"
            tabIndex={-1}
            aria-hidden
            onChange={(e) => {
              void onUpload(e.target.files?.[0]);
              e.target.value = '';
            }}
          />
          <button type="button" className={pill} onClick={() => void copy('ai-prompt', 'The AI prompt', AI_PROMPT)}>
            {copiedKey === 'ai-prompt' ? <Check size={14} /> : <Sparkles size={14} />}
            <span>{copiedKey === 'ai-prompt' ? 'Prompt copied' : 'Copy AI prompt'}</span>
          </button>
          <button type="button" className={pill} onClick={() => void refresh()} disabled={loading} aria-label="Reload the theme list">
            <RefreshCw size={14} className={loading ? 'animate-spin' : ''} />
          </button>
        </div>
        <p className="text-[11px] opacity-65">
          Copy AI prompt: paste it into any AI chat, describe the look you want, then paste its answer here with New theme.
        </p>

        <div role="status" aria-live="polite" className="min-h-[1rem]">
          {notice && (
            <p className={`text-xs font-bold ${notice.tone === 'ok' ? 'text-emerald-400 theme-status-ok' : 'text-rose-400 theme-status-error'}`}>{notice.text}</p>
          )}
        </div>

        {dupFrom && (
          <form
            className="elevated-pill rounded-2xl p-3 space-y-2"
            aria-labelledby="dup-heading"
            onSubmit={(e) => {
              e.preventDefault();
              createDuplicate();
            }}
          >
            <div className="flex items-center justify-between gap-2">
              <h3 id="dup-heading" className="text-xs font-bold">
                Duplicate &ldquo;{dupFrom.name}&rdquo; as a new theme
              </h3>
              <button type="button" className={smallPill} onClick={() => setDupFrom(null)} aria-label="Cancel duplicating">
                <X size={12} />
              </button>
            </div>
            <label htmlFor="dup-name" className="block text-[11px] font-bold opacity-80">
              Name for the copy
            </label>
            <input
              id="dup-name"
              ref={dupNameRef}
              value={dupName}
              maxLength={40}
              onChange={(e) => setDupName(e.target.value)}
              className="w-full rounded-xl px-3 py-2 text-sm bg-transparent border border-[var(--border-subtle)]"
              autoComplete="off"
            />
            <label htmlFor="dup-author" className="block text-[11px] font-bold opacity-80">
              Your name (optional, shown as &ldquo;by &hellip;&rdquo; on the Tonal)
            </label>
            <input
              id="dup-author"
              value={dupAuthor}
              maxLength={60}
              onChange={(e) => setDupAuthor(e.target.value)}
              className="w-full rounded-xl px-3 py-2 text-sm bg-transparent border border-[var(--border-subtle)]"
              autoComplete="name"
            />
            <p className="text-[11px] opacity-65">
              {dupName.trim() ? <>Its id will be <code>{idFromName(dupName, takenIds(listing))}</code>.</> : 'Type a name for the copy.'}
            </p>
            <div className="flex flex-wrap gap-2">
              <button type="submit" className={pill} disabled={!dupName.trim() || saving}>
                <CopyPlus size={14} />
                <span>Create copy</span>
              </button>
              <button type="button" className={pill} onClick={() => setDupFrom(null)}>
                <span>Cancel</span>
              </button>
            </div>
          </form>
        )}

        {manualCopy && (
          <div className="elevated-pill rounded-2xl p-3 space-y-2">
            <div className="flex items-center justify-between gap-2">
              <label htmlFor="manual-copy" className="text-xs font-bold">
                Couldn&apos;t copy automatically. Select the text below and copy it ({manualCopy.label}).
              </label>
              <button type="button" className={smallPill} onClick={() => setManualCopy(null)} aria-label="Close">
                <X size={12} />
              </button>
            </div>
            <textarea
              id="manual-copy"
              readOnly
              value={manualCopy.text}
              onFocus={(e) => e.currentTarget.select()}
              className="w-full h-40 rounded-xl p-2 text-[11px] font-mono bg-transparent border border-[var(--border-subtle)]"
            />
          </div>
        )}

        <div>
          <h3 className="text-xs uppercase tracking-widest font-bold opacity-70">Built in</h3>
          <ul className="mt-2 space-y-2">
            {builtIns.map((entry) => (
              <ThemeRow
                key={entry.key}
                entry={entry}
                selected={selection.kind === 'entry' && selection.key === entry.key}
                copied={copiedKey === `json:${entry.key}`}
                onPreview={() => select(entry)}
                onCopy={() => void copy(`json:${entry.key}`, `"${entry.name}" JSON`, entry.text)}
                onDownload={() => downloadText(themeFileName(entry.id), entry.text)}
                onDuplicate={() => duplicate(entry)}
                busy={saving}
              />
            ))}
          </ul>
        </div>

        <div>
          <h3 className="text-xs uppercase tracking-widest font-bold opacity-70">
            Household library{' '}
            <span className="normal-case tracking-normal font-semibold">
              ({liveCount} of {maxThemes})
            </span>
          </h3>
          {listError ? (
            <p className="mt-2 text-xs font-bold text-rose-400 theme-status-error" role="alert">
              {listError}
            </p>
          ) : library.length === 0 ? (
            <p className="mt-2 text-xs opacity-70">{loading ? 'Loading…' : 'No themes yet. Start with New theme, Upload .json, or Duplicate a built-in.'}</p>
          ) : (
            <ul className="mt-2 space-y-2">
              {library.map((entry) => (
                <ThemeRow
                  key={entry.key}
                  entry={entry}
                  selected={selection.kind === 'entry' && selection.key === entry.key}
                  copied={copiedKey === `json:${entry.key}`}
                  onPreview={() => select(entry)}
                  onCopy={() => void copy(`json:${entry.key}`, `"${entry.name}" JSON`, entry.text)}
                  onDownload={() => downloadText(themeFileName(entry.id), entry.text)}
                  onDuplicate={() => duplicate(entry)}
                  onEdit={() => openEditor(entry.text)}
                  onDelete={() => void remove(entry)}
                  busy={saving}
                />
              ))}
            </ul>
          )}
        </div>
      </section>

      {/* The editor */}
      {editorOpen && (
        <section className="surface-card rounded-3xl p-6 space-y-4" aria-labelledby="theme-editor-heading">
          <div className="flex items-center justify-between gap-2">
            <h2 id="theme-editor-heading" className="text-lg font-black">
              Theme editor
            </h2>
            <button type="button" className={smallPill} onClick={closeEditor} disabled={saving}>
              <X size={12} />
              <span>Close</span>
            </button>
          </div>
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            <div className="space-y-2">
              <label htmlFor="theme-json" className="text-xs font-bold block">
                Theme JSON
              </label>
              <textarea
                id="theme-json"
                ref={editorRef}
                value={text}
                onChange={(e) => changeText(e.target.value)}
                readOnly={saving}
                spellCheck={false}
                autoCapitalize="off"
                autoCorrect="off"
                aria-describedby="theme-check-summary"
                placeholder={'Paste a theme here, for example the JSON an AI chat made for you.\n\n{\n    "format": "swonal-theme",\n    ...\n}'}
                className="w-full h-72 md:h-96 rounded-2xl p-3 text-[12px] leading-snug font-mono bg-transparent border border-[var(--border-subtle)] focus:border-[var(--accent-primary)] outline-none"
              />
              {fenceNote && <p className="text-[11px] opacity-70">Removed the ``` code fence around the JSON.</p>}
              <div className="flex flex-wrap gap-2">
                <button
                  type="button"
                  disabled={!canSave}
                  onClick={() => void save(text)}
                  className="px-4 py-2 rounded-xl text-xs font-black inline-flex items-center gap-1.5 disabled:opacity-50"
                  style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                >
                  <Save size={14} />
                  <span>{saving ? 'Saving…' : 'Save to library'}</span>
                </button>
                <button type="button" className={pill} onClick={() => setSelection({ kind: 'editor' })} disabled={selection.kind === 'editor'}>
                  <Eye size={14} />
                  <span>Preview this</span>
                </button>
              </div>
            </div>

            <div id="theme-check" className="space-y-2 text-xs">
              <p className="font-bold">Check</p>
              <p id="theme-check-summary" className="sr-only" aria-live="polite">
                {checkSummary}
              </p>
              {!text.trim() ? (
                <p className="opacity-70">Paste or type a theme; it&apos;s checked as you type, with the same rules the Tonal uses.</p>
              ) : validating || !current ? (
                <p className="opacity-70">Checking…</p>
              ) : current.ok ? (
                <p className="font-bold text-emerald-400 theme-status-ok">
                  <Check size={13} className="inline -mt-0.5 mr-1" />
                  Ready to save: &quot;{current.theme?.name}&quot;, version {current.theme?.version}.
                </p>
              ) : current.unreachable ? (
                <p className="font-bold text-rose-400 theme-status-error">
                  {current.error}
                </p>
              ) : (
                <div className="space-y-2">
                  <p className="font-bold text-rose-400 theme-status-error">
                    <AlertTriangle size={13} className="inline -mt-0.5 mr-1" />
                    {/^contrast check failed/.test(current.error ?? '')
                      ? `Not accepted yet: ${current.reasons.length} readability ${current.reasons.length === 1 ? 'check' : 'checks'} failed.`
                      : `Not accepted yet: ${current.error}`}
                  </p>
                  {current.error && errorHint(current.error) && <p className="opacity-85">{errorHint(current.error)}</p>}
                  {current.reasons.length > 1 || /^contrast/.test(current.error ?? '') ? (
                    <ul className="list-disc pl-4 space-y-1">
                      {failures.map((f, i) => (
                        <li key={i}>{f.text}</li>
                      ))}
                    </ul>
                  ) : null}
                  <button
                    type="button"
                    className={smallPill}
                    onClick={() =>
                      void copy(
                        'problems',
                        'The problems',
                        `swonal rejected the theme:\n${(current.reasons.length > 0 ? current.reasons : [current.error ?? '']).map((l) => `- ${l}`).join('\n')}\nPlease fix it and reply with the whole corrected JSON.`
                      )
                    }
                  >
                    <Copy size={12} />
                    <span>{copiedKey === 'problems' ? 'Copied' : 'Copy the problems for your AI'}</span>
                  </button>
                </div>
              )}
              {current?.warnings && current.warnings.length > 0 && (
                <ul className="space-y-1">
                  {current.warnings.map((w) => (
                    <li key={w} className="font-bold text-amber-400 theme-status-warn">
                      Warning: {w}.
                    </li>
                  ))}
                </ul>
              )}
              {saveOutcome && (
                <div className="space-y-2 pt-1">
                  <p className={`font-bold ${saveOutcome.kind === 'conflict' ? 'text-amber-400 theme-status-warn' : 'text-rose-400 theme-status-error'}`}>{saveOutcomeMessage(saveOutcome)}</p>
                  {saveOutcome.kind === 'conflict' && nextVersion(saveOutcome.storedVersion) !== null && (
                    <button type="button" className={pill} disabled={saving} onClick={() => void saveAsNextVersion()}>
                      <Save size={14} />
                      <span>Save as version {nextVersion(saveOutcome.storedVersion)}</span>
                    </button>
                  )}
                  {saveOutcome.kind === 'invalid' && saveOutcome.reasons.length > 1 && (
                    <ul className="list-disc pl-4 space-y-1">
                      {readableFailures(saveOutcome.reasons).map((f, i) => (
                        <li key={i}>{f.text}</li>
                      ))}
                    </ul>
                  )}
                </div>
              )}
            </div>
          </div>
        </section>
      )}

      {/* The preview */}
      <section className="surface-card rounded-3xl p-6 space-y-4" aria-labelledby="theme-preview-heading">
        <div>
          <h2 id="theme-preview-heading" className="text-lg font-black">
            Preview{previewName ? `: ${previewName}` : ''}
          </h2>
          <p className="text-xs opacity-70">
            An approximation of the workout screen, drawn from the theme&apos;s colors, font and corners. The Tonal is the real thing.
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-x-5 gap-y-3">
          <div className="flex items-center gap-1.5" role="group" aria-label="Mode">
            <button type="button" aria-pressed={previewDark} onClick={() => setPreviewDark(true)} className={`${smallPill} min-h-11 px-3.5`} style={previewDark ? activeToggle : undefined}>
              <Moon size={12} />
              <span>Dark</span>
            </button>
            <button type="button" aria-pressed={!previewDark} onClick={() => setPreviewDark(false)} className={`${smallPill} min-h-11 px-3.5`} style={!previewDark ? activeToggle : undefined}>
              <Sun size={12} />
              <span>Light</span>
            </button>
          </div>
          <div className="flex flex-wrap items-center gap-1.5" role="group" aria-label="Accent">
            {ACCENT_SWATCHES.map((s) => (
              <button
                key={s.hex}
                type="button"
                aria-pressed={accentHex === s.hex}
                aria-label={s.name}
                title={s.name}
                onClick={() => setAccentHex(s.hex)}
                className="w-11 h-11 rounded-full border-2"
                style={{
                  backgroundColor: s.hex,
                  borderColor: accentHex === s.hex ? 'var(--text-primary)' : 'transparent',
                  boxShadow: accentHex === s.hex ? '0 0 0 2px var(--bg-canvas)' : undefined,
                }}
              />
            ))}
            {ownAccentIsCustom && (
              <button
                type="button"
                aria-pressed={accentHex === ownAccent}
                aria-label={`Your accent ${ownAccent}`}
                title={`Your accent ${ownAccent}`}
                onClick={() => setAccentHex(ownAccent)}
                className="h-11 px-3 rounded-full border-2 text-[11px] font-bold"
                style={{ borderColor: accentHex === ownAccent ? 'var(--text-primary)' : 'var(--border-subtle)' }}
              >
                <span className="inline-block w-3 h-3 rounded-full align-[-2px] mr-1" style={{ backgroundColor: ownAccent }} />
                Yours
              </button>
            )}
            <span className="text-[11px] opacity-70 ml-1">
              {ACCENT_SWATCHES.find((s) => s.hex === accentHex)?.name ?? `Your accent ${accentHex}`}
            </span>
          </div>
          <label className="flex items-center gap-1.5 text-[11px] font-bold cursor-pointer">
            <input type="checkbox" checked={showLocked} onChange={(e) => setShowLocked(e.target.checked)} />
            Outline what a theme can&apos;t change
          </label>
        </div>

        {previewPack ? (
          <div className="grid grid-cols-1 sm:grid-cols-[minmax(0,360px)_1fr] gap-5 items-start">
            <ThemePreview pack={previewPack} isDark={previewDark} accentHex={accentHex} showLocked={showLocked} />
            <div className="space-y-3 text-xs">
              {!previewDark && !previewPack.light && (
                <p className="opacity-80">This theme has no light variant, so light mode shows Classic&apos;s light colors (with its font and corners).</p>
              )}
              {advice.length > 0 && (
                <div className="space-y-1">
                  <p className="font-bold text-amber-400 theme-status-warn">Hard to read with your accent {ownAccent}:</p>
                  <ul className="list-disc pl-4 space-y-1 opacity-85">
                    {advice.map((a, i) => (
                      <li key={i}>{a.text}</li>
                    ))}
                  </ul>
                  <p className="opacity-70">Your Tonal marks this theme &quot;Low contrast&quot; for you. It still works; a swatch accent reads better.</p>
                </div>
              )}
              <p>
                <span className="font-bold">Font:</span> {fontLabel(previewPack.fontFamily)} · <span className="font-bold">Corners:</span>{' '}
                {cornersLabel(previewPack.corners)}. They change on the Tonal only while the weight is off.
              </p>
              {showLocked && (
                <p className="opacity-80">
                  Outlined: the WEIGHT OFF pill (always Classic&apos;s colors), the warning banner (fixed safety colors and corners) and the dial&apos;s
                  fonts. No theme can change them.
                </p>
              )}
              <details>
                <summary className="cursor-pointer font-bold">What each color paints</summary>
                <ul className="mt-2 space-y-1.5">
                  {Object.entries(COLOR_KEY_DESCRIPTIONS).map(([key, description]) => (
                    <li key={key}>
                      <code className="font-mono font-bold">{key}</code>: <span className="opacity-80">{description}</span>
                    </li>
                  ))}
                </ul>
              </details>
            </div>
          </div>
        ) : (
          <p className="text-xs opacity-70">
            {selection.kind === 'editor' ? 'The preview appears once the editor holds a JSON object.' : 'Pick a theme to preview.'}
          </p>
        )}
      </section>
    </div>
  );
};

interface ThemeRowProps {
  entry: ThemeEntry;
  selected: boolean;
  copied: boolean;
  onPreview: () => void;
  onCopy: () => void;
  onDownload: () => void;
  onDuplicate: () => void;
  onEdit?: () => void;
  onDelete?: () => void;
  /** A save is in flight: Duplicate and Edit would replace the editor's text under it. */
  busy?: boolean;
}

function ThemeRow({ entry, selected, copied, onPreview, onCopy, onDownload, onDuplicate, onEdit, onDelete, busy = false }: ThemeRowProps) {
  const strip = entry.pack ? swatchStrip(entry.pack) : [];
  const meta = [
    entry.author ? `by ${entry.author}` : null,
    entry.version !== null && !entry.builtIn ? `version ${entry.version}` : null,
    `${fontLabel(entry.fontFamily)} · ${cornersLabel(entry.corners)}`,
  ]
    .filter(Boolean)
    .join(' · ');
  return (
    <li
      className={`rounded-2xl p-3 border flex flex-col gap-2.5 ${selected ? 'border-2' : 'elevated-pill'}`}
      style={selected ? { borderColor: 'var(--accent-primary)', backgroundColor: 'var(--accent-muted)' } : undefined}
    >
      <div className="flex items-center gap-3 min-w-0 flex-1">
        <div className="flex shrink-0 rounded-md overflow-hidden border border-[var(--border-subtle)]" aria-hidden>
          {strip.map((color, i) => (
            <span key={i} className="w-3.5 h-8" style={{ backgroundColor: `#${color.length === 9 ? color.slice(3) : color.slice(1)}` }} />
          ))}
        </div>
        <div className="min-w-0">
          <p className="text-sm font-bold flex flex-wrap items-center gap-1.5">
            <span className="break-words">{entry.name}</span>
            {entry.builtIn && (
              <span className="px-1.5 py-0.5 rounded-md text-[10px] font-bold border border-[var(--border-subtle)] opacity-80">Built-in</span>
            )}
            {entry.warnings.length > 0 && (
              <span
                className="px-1.5 py-0.5 rounded-md text-[10px] font-bold bg-amber-500/15 text-amber-400 theme-status-warn border border-amber-500/35"
                title={entry.warnings.join('\n')}
              >
                {entry.warnings.length === 1 ? '1 warning' : `${entry.warnings.length} warnings`}
              </span>
            )}
          </p>
          <p className="text-[11px] opacity-70 break-words">{meta}</p>
          {entry.warnings.length > 0 && <p className="text-[11px] text-amber-400 theme-status-warn">{entry.warnings.join('. ')}.</p>}
          {entry.loadError && <p className="text-[11px] font-bold text-rose-400 theme-status-error">Couldn&apos;t load: {entry.loadError}</p>}
        </div>
      </div>
      <div className="flex flex-wrap gap-1.5">
        <button type="button" className={smallPill} onClick={onPreview} aria-pressed={selected} aria-label={`Preview ${entry.name}`}>
          <Eye size={12} />
          <span>Preview</span>
        </button>
        <button type="button" className={smallPill} onClick={onCopy} aria-label={`Copy ${entry.name} JSON`}>
          {copied ? <Check size={12} /> : <Copy size={12} />}
          <span>{copied ? 'Copied' : 'Copy JSON'}</span>
        </button>
        <button type="button" className={smallPill} onClick={onDownload} aria-label={`Download ${entry.name} as a .json file`}>
          <Download size={12} />
          <span>.json</span>
        </button>
        <button type="button" className={smallPill} onClick={onDuplicate} disabled={busy} aria-label={`Duplicate ${entry.name} as a new theme`}>
          <CopyPlus size={12} />
          <span>Duplicate</span>
        </button>
        {onEdit && (
          <button type="button" className={smallPill} onClick={onEdit} disabled={busy} aria-label={`Edit ${entry.name}`}>
            <Pencil size={12} />
            <span>Edit</span>
          </button>
        )}
        {onDelete && (
          <button type="button" className={`${smallPill} text-rose-400 theme-status-error`} onClick={onDelete} aria-label={`Delete ${entry.name}`}>
            <Trash2 size={12} />
            <span>Delete</span>
          </button>
        )}
      </div>
    </li>
  );
}

export default ThemesPanel;
