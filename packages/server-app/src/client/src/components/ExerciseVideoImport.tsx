import { useEffect, useRef, useState } from 'react';
import { Upload } from 'lucide-react';

export function ExerciseVideoImport({ onImported }: { onImported: () => void }) {
  const [file, setFile] = useState<File>();
  const [message, setMessage] = useState('');
  const [uploading, setUploading] = useState(false);
  const [overwriteExistingMedia, setOverwriteExistingMedia] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  async function upload() {
    if (!file || uploading) return;
    const controller = new AbortController();
    request.current = controller;
    setUploading(true);
    setMessage('Uploading and checking exercise videos…');
    try {
      const query = overwriteExistingMedia ? '?overwrite=true' : '';
      const response = await fetch(`/api/exercises/videos/import${query}`, {
        method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file,
        signal: controller.signal,
      });
      const result = await response.json();
      if (!response.ok) throw new Error(result.error || 'Video import failed.');
      if (controller.signal.aborted) return;
      setMessage(`Available: ${result.imported}. Skipped: ${result.skipped.length}${result.skipped.length ? ` (${result.skipped.join(', ')})` : ''}.`);
      setFile(undefined);
      setOverwriteExistingMedia(false);
      if (input.current) input.current.value = '';
      onImported();
    } catch (error) {
      if (!controller.signal.aborted) setMessage(error instanceof Error ? error.message : 'Video import failed.');
    } finally {
      if (!controller.signal.aborted) setUploading(false);
    }
  }

  return (
    <details className="rounded-xl border border-current/20 px-3">
      <summary className="cursor-pointer py-3 font-bold"><Upload className="inline mr-2" size={17} />Import exercise videos</summary>
      <div className="space-y-3 pb-3 text-sm">
        <p>Choose a video ZIP containing animations named by exercise catalog key. Videos replace stock diagrams and previously imported demos.</p>
        <label className="block">Video ZIP · up to 128 MiB
          <input ref={input} type="file" accept=".zip" disabled={uploading}
            className="mt-2 block w-full file:mr-2 file:rounded-xl file:px-3 file:min-h-12"
            onChange={event => {
              const selected = event.target.files?.[0];
              const invalid = selected && (selected.size === 0 || selected.size > 128 * 1024 * 1024);
              setMessage(invalid ? 'Choose a ZIP up to 128 MiB.' : '');
              setFile(invalid ? undefined : selected);
            }} />
        </label>
        <label className="flex min-h-12 items-center gap-3">
          <input type="checkbox" className="h-5 w-5 shrink-0" checked={overwriteExistingMedia} disabled={uploading}
            onChange={event => setOverwriteExistingMedia(event.target.checked)} />
          <span>Overwrite existing media, including custom videos and images, for exercises in this ZIP.</span>
        </label>
        <button type="button" className="elevated-pill min-h-12 rounded-xl px-4 py-2 text-sm font-bold disabled:opacity-50"
          disabled={!file || uploading} onClick={upload}>{uploading ? 'Importing…' : 'Import videos'}</button>
        {message && <p role="status">{message}</p>}
      </div>
    </details>
  );
}
