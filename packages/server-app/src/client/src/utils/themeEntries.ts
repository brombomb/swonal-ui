/**
 * The Themes page's list: the built-ins (from packages/theme-packs/builtins) and the household
 * library (from GET /api/themes), each with what the page shows and what Copy / Download export.
 */
import { parseThemePack } from '../../../server/themes/themePackCodec';
import { DEFAULT_CORNERS, DEFAULT_FONT_FAMILY } from '../../../server/themes/themePackConstants';
import type { ThemeLibraryListing } from './themeLibraryApi';
import { PreviewPack, previewPackFromText } from './themePreview';

export interface ThemeEntry {
  /** Unique in the list: `builtin:<id>` or `library:<id>`. */
  key: string;
  id: string;
  builtIn: boolean;
  name: string;
  author: string;
  version: number | null;
  /** What Copy JSON and Download export: a library theme's stored text as is, a built-in's file. */
  text: string;
  /** For the preview and the swatch strip (lenient: whatever colors parse). */
  pack: PreviewPack | null;
  fontFamily: string;
  corners: string;
  /** The validator's warnings for this text (unknown font or corner style). */
  warnings: string[];
  /** Why a stored theme can't be used (the kiosk lists it as "Couldn't load"), else null. */
  loadError: string | null;
}

export function builtInEntries(files: ReadonlyArray<{ id: string; text: string }>): ThemeEntry[] {
  return files.map(({ id, text }) => {
    const pack = previewPackFromText(text);
    return {
      key: `builtin:${id}`,
      id,
      builtIn: true,
      name: pack?.name || id,
      author: pack?.author ?? '',
      version: pack?.version ?? null,
      text,
      pack,
      fontFamily: pack?.fontFamily ?? DEFAULT_FONT_FAMILY,
      corners: pack?.corners ?? DEFAULT_CORNERS,
      warnings: [],
      loadError: null,
    };
  });
}

/** The live (not deleted) library themes, by name. */
export function libraryEntries(listing: ThemeLibraryListing | null): ThemeEntry[] {
  if (!listing) return [];
  return listing.themes
    .filter((t) => !t.deleted && typeof t.json === 'string')
    .map((t) => {
      const text = t.json as string;
      const parsed = parseThemePack(text);
      const pack = previewPackFromText(text);
      return {
        key: `library:${t.id}`,
        id: t.id,
        builtIn: false,
        name: t.name,
        author: t.author,
        version: t.version,
        text,
        pack,
        fontFamily: parsed.ok ? parsed.pack.fontFamily : pack?.fontFamily ?? DEFAULT_FONT_FAMILY,
        corners: parsed.ok ? parsed.pack.corners : pack?.corners ?? DEFAULT_CORNERS,
        warnings: parsed.ok ? parsed.warnings : [],
        loadError: parsed.ok ? null : parsed.reason,
      };
    })
    .sort((a, b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id));
}

/** Every id in use, deleted themes included (a new theme can't reuse a deleted id at version 1). */
export function takenIds(listing: ThemeLibraryListing | null): string[] {
  return listing ? listing.themes.map((t) => t.id) : [];
}
