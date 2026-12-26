/**
 * What the Themes page bundles from packages/theme-packs: the built-in packs exactly as the kiosk's
 * codec writes them (for export and as templates), the AI prompt and what each color key paints.
 * They come from ../generated/themeAssets.ts, a mirror that packages/theme-packs/generate-docs.mjs
 * writes (tests/themeDocs.test.ts fails while it's stale), so nothing outside packages/server-app is
 * read at build time.
 */
import { AI_PROMPT_SOURCE, BUILT_IN_TEXTS, COLOR_KEY_DESCRIPTIONS } from '../generated/themeAssets';
import { promptForCopy } from './themeLibraryApi';

export { BUILT_IN_TEXTS, COLOR_KEY_DESCRIPTIONS };

/** The prompt the "Copy AI prompt" button copies. */
export const AI_PROMPT: string = promptForCopy(AI_PROMPT_SOURCE);
