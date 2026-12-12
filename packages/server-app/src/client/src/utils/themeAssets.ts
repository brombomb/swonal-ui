/**
 * Files from packages/theme-packs bundled into the Companion at build time (Vite inlines them): the
 * built-in packs exactly as the kiosk's codec writes them (for export and as templates), the AI
 * prompt and what each color key paints. In Docker builds packages/theme-packs comes in as the
 * named build context "theme-packs" (see the Dockerfile), at the same relative path.
 */
import { BUILT_IN_IDS } from '../../../server/themes/themePackConstants';
import { promptForCopy } from './themeLibraryApi';
import aiPromptSource from '../../../../../theme-packs/ai-prompt.md?raw';
import descriptions from '../../../../../theme-packs/descriptions.json';

const builtInFiles = import.meta.glob<string>('../../../../../theme-packs/builtins/*.json', {
  query: '?raw',
  import: 'default',
  eager: true,
});

/** Each built-in pack's file text, in picker order (Classic first). */
export const BUILT_IN_TEXTS: ReadonlyArray<{ id: string; text: string }> = BUILT_IN_IDS.map((id) => {
  const entry = Object.entries(builtInFiles).find(([file]) => file.endsWith(`/builtins/${id}.json`));
  if (!entry) throw new Error(`packages/theme-packs/builtins/${id}.json is missing`);
  return { id, text: entry[1] };
});

/** The prompt the "Copy AI prompt" button copies. */
export const AI_PROMPT: string = promptForCopy(aiPromptSource);

/** What each color key paints (packages/theme-packs/descriptions.json). */
export const COLOR_KEY_DESCRIPTIONS: Readonly<Record<string, string>> = descriptions.colorKeys;
