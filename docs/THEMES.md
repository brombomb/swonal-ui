# Themes

A **theme pack** changes how the swonal kiosk looks: the colors of the background, cards, buttons, dialogs, text, borders and the load dial's idle disk, plus a font and a corner style. Each lifter picks their own theme on the Tonal in **Settings → Profiles**, and their light/dark mode picks the theme's dark or light variant.

swonal comes with four built-in themes (Classic, Graphite, Midnight and High Contrast). You can add your own: a theme is a small JSON text file, so you can write one by hand, ask an AI chat to make one, or copy one from a friend. The **Themes** page in the web Companion checks it, shows a preview and loads it onto your Tonal.

This guide is for anyone making a theme (with or without an AI) and for contributors working on the theme code.

- [What a theme can and can't change](#what-a-theme-can-and-cant-change)
- [Quick start with an AI chat](#quick-start-with-an-ai-chat)
- [Loading a theme](#loading-a-theme)
- [The format](#the-format)
- [The readability checks](#the-readability-checks)
- [Updating, deleting and sharing](#updating-deleting-and-sharing)
- [Troubleshooting](#troubleshooting)
- [For contributors](#for-contributors)

## What a theme can and can't change

![Which theme key paints which part of the workout screen](themes-screen-map.svg)

A theme **can** change:

- The colors listed under [Color keys](#color-keys), separately for dark and light mode. Any color it leaves out stays as in Classic.
- The UI font: one of the three fonts bundled in the app. A theme can't bring its own font file.
- The corner style: sharp, standard or round.

A theme **can't** change these, on purpose:

- **The accent color.** Each lifter picks their own accent in their profile, and it's drawn on top of any theme. That's why every theme has to read well with every accent swatch (see [The readability checks](#the-readability-checks)).
- **The safety colors.** Warnings (amber), errors (red) and success messages (green) look the same in every theme, so a warning always looks like a warning.
- **The dial's WEIGHT ON / WEIGHT OFF pill.** It always uses Classic's colors (WEIGHT ON is the accent), so the control that turns the weight off looks the same whatever theme is on.
- **The fonts of the load dial and the safety banners**, and the corners of the safety banners and every WEIGHT OFF button. The dial's weight number stays in JetBrains Mono, and numbers everywhere stay in JetBrains Mono.
- **Text sizes, layout, images, sounds and behavior.** A theme is colors, one font choice and one corner choice. It contains no code and no images, which is why it's safe to share.

**Fonts and corners only change while the weight is off.** A new font can change the height of text, and that could move or resize the dial and the WEIGHT OFF button mid-set. So when a lifter's theme changes while the weight is on (for example when Work-In switches lifters after a set), the colors change at once and the font and corners wait until the Tonal reports the weight off.

## Quick start with an AI chat

1. Open the Companion's **Settings → Profiles → Themes** page and press **Copy AI prompt**. (You can also copy the prompt from [packages/theme-packs/ai-prompt.md](../packages/theme-packs/ai-prompt.md).)
2. Paste it into any AI chat (ChatGPT, Claude, Gemini, ...). Replace the line in brackets with the look you want, for example "deep forest green with warm cream text, calm, round corners", and send it.
3. Copy the JSON it replies with, go back to the Themes page, press **New theme** and paste it into the editor.
4. The page checks it as you type. If it lists problems, paste them back into the chat and ask it to fix them; or fix the colors yourself.
5. Look at the preview in dark and light mode with a few accent colors, then press **Save to library**. Your Tonal shows the theme in **Settings → Profiles** within a few seconds.

The prompt has everything the AI needs: the format, what every color paints, the allowed fonts and corners, the readability rules and a complete example.

## Loading a theme

Use **Themes** at the end of the Companion's **Settings → Profiles** (`/settings?tab=themes` opens it directly):

- **Without a home server** (standalone): open the Companion the Tonal serves itself, `http://<TONAL_IP>:53013/settings?tab=themes`, while the Tonal is awake. Themes are stored on the Tonal.
- **With a home server** (server sync): open the home server's Companion, `http://<SERVER_IP>:3000/settings?tab=themes`. The server keeps the household's themes and every Tonal gets them automatically (and checks each one again before using it). The Tonal's own Companion can show the themes but not change them, because the next sync would overwrite the change; it tells you to use the home server's page.

On the page you can:

- **New theme**: paste JSON or upload a `.json` file. It's checked as you type (the same check the Tonal runs), and problems are listed in plain words next to the editor.
- **Preview**: a mock of the workout screen drawn from the theme, in dark and light, with any accent swatch. It's an approximation; the Tonal is the real thing. The parts a theme can't change are drawn with their fixed colors and outlined.
- **Save to library**: stores the theme. The household library holds up to 24 themes.
- **Copy JSON** and **Download .json** for any theme, built-ins included.
- **Duplicate**: asks for the copy's name (and, optionally, your name as its author), then opens the copy in the editor as a new theme: version 1, with an id made from the name. Built-ins make good starting points.
- **Delete** (your own themes only).

Then pick the theme on the Tonal: **Settings → Profiles**, under the built-ins. Each lifter picks for themselves.

You can also use the API directly (`PUT /api/themes/<id>` with `{"json": "<the file's text>"}`); see `packages/server-app/src/server/routes/themeRoutes.ts`.

## The format

A theme is one JSON object. A short one, which only changes a few dark colors and the corners:

```json
{
    "format": "swonal-theme",
    "schemaVersion": 1,
    "id": "ember",
    "name": "Ember",
    "version": 1,
    "author": "Sam",
    "dark": {
        "canvas": "#0E0907",
        "canvasCenter": "#1F120C",
        "textMuted": "#B8A79C",
        "dialIdleEdge": "#0E0907"
    },
    "shape": { "corners": "round" }
}
```

A JSON Schema for editors and AIs is in [packages/theme-packs/theme-pack.schema.json](../packages/theme-packs/theme-pack.schema.json). It checks the structure only; the readability checks need the validator (the Themes page, or `POST /api/themes/validate`).

### Fields

| Field | Required | Rules |
| --- | --- | --- |
| `format` | yes | Exactly `"swonal-theme"`. |
| `schemaVersion` | yes | Exactly `1`, written as a plain number (not `1.0`). |
| `id` | yes | 1-40 lowercase letters, digits or dashes, starting with a letter or digit. It identifies the theme: uploading a theme with the same id replaces the old one (if its version is higher). It can't be a built-in's id. |
| `name` | yes | 1-40 characters, shown in the picker. Spaces at either end are trimmed first; an emoji counts as 2 (lengths are UTF-16 units). No control or text-direction characters. |
| `version` | yes | A whole number, at least 1, written as a plain number. Raise it every time you change a theme that's already loaded. |
| `author` | no | Up to 60 characters (trimmed, an emoji counts as 2), shown under the name. |
| `dark` | yes | The colors for dark mode: an object with any of the [color keys](#color-keys). |
| `light` | no | The colors for light mode, the same keys. Without it, light mode shows Classic's light colors. |
| `typography` | no | `{"family": "<font id>"}`, see [Font](#font). Applies to both variants. |
| `shape` | no | `{"corners": "<style>"}`, see [Corners](#corners). Applies to both variants. |

Keys the app doesn't know are ignored, so a theme made for a newer app still loads.

### Colors

Colors are text in one of two forms:

- `#RRGGBB`: an opaque color, like `#0E0907`.
- `#AARRGGBB`: a color with transparency, where the **alpha comes first**: `#80FFFFFF` is white at 50%, `#14FFFFFF` is white at 8%. This is Android's order, not the web's `#RRGGBBAA`.

Upper or lower case both work. Names (`"red"`), `rgb()` and three-digit forms (`#FFF`) don't. Translucent colors are drawn over the `canvas`, and the readability checks measure them that way.

### Color keys

<!-- BEGIN GENERATED color-keys -->
| Key | What it paints | Classic dark | Classic light |
| --- | --- | --- | --- |
| `canvas` | The screen background behind everything, and the base every translucent color is drawn over. Must be opaque. Dark in the dark variant, light in the light one. | `#06090E` | `#E9EEF5` |
| `canvasCenter` | The soft glow at the top center of the background: a radial gradient from this color out to canvas. | `#0A101D` | `#FFFFFF` |
| `surfaceTop` | The top of the main cards' vertical gradient: the top bar, the exercise card and the set controls. | `#E0101726` | `#F5FFFFFF` |
| `surfaceBottom` | The bottom of the main cards' gradient. | `#EB0A0F1A` | `#F0F7F9FC` |
| `surfaceSolid` | Solid panels and popups (quick preferences, the web page frame), and the outer edge of the dial's disk while the weight is on. | `#F00C121E` | `#F7FFFFFF` |
| `elevated` | Raised buttons, pills and chips (icon buttons, the weight steppers, profile pills that aren't active), and the dial's outer track ring. | `#B81A2438` | `#D9E2E8F0` |
| `secondaryBar` | Secondary bars, such as the music dock at the bottom of the workout screen. | `#C7121A2A` | `#E0EEF2F8` |
| `dialog` | Dialog and sheet backgrounds (Settings, the workout library, summaries, the screen sleep warning). | `#F50A0F19` | `#F7FFFFFF` |
| `textPrimary` | Main text: titles, labels, numbers, and the dial's weight number and unit label. | `#F8FAFC` | `#0F172A` |
| `textMuted` | Secondary text: hints, captions, subtitles, and (faded) the dial's tick ring and idle progress arc. | `#94A3B8` | `#475569` |
| `borderSubtle` | Thin outlines around cards, buttons and the dial's disk, and the sides of beveled surfaces. | `#12FFFFFF` | `#290F172A` |
| `borderTopHighlight` | The lit top edge of beveled cards, bars and dialogs. | `#24FFFFFF` | `#240F172A` |
| `borderBottomFade` | The shaded bottom edge of beveled cards, bars and dialogs. | `#08FFFFFF` | `#380F172A` |
| `gridLine` | The faint grid on the background (small crosses in dark mode, lines in light mode) and chart grid lines in History. | `#0CFFFFFF` | `#090F172A` |
| `notchTick` | Center marks on sliders, such as the form symmetry slider's middle line. | `#40FFFFFF` | `#400F172A` |
| `dialIdleCenter` | The center of the load dial's disk while the weight is off (a radial gradient: center, mid, edge). | `#F21C273C` | `#FFFFFF` |
| `dialIdleMid` | The middle ring of the idle dial disk's gradient. | `#FA0C121E` | `#F1F5F9` |
| `dialIdleEdge` | The outer edge of the idle dial disk's gradient. | `#070A12` | `#E2E8F0` |
<!-- END GENERATED color-keys -->

### Font

<!-- BEGIN GENERATED fonts -->
| `typography.family` | Font |
| --- | --- |
| `inter` (default) | Inter |
| `atkinson-hyperlegible-next` | Atkinson Hyperlegible |
| `barlow` | Barlow |
<!-- END GENERATED fonts -->

A font this app doesn't have (say, from a theme made for a newer version) isn't an error: the theme loads with Inter and the Themes page shows a warning. Numbers stay in JetBrains Mono in every theme.

### Corners

<!-- BEGIN GENERATED corners -->
| `shape.corners` | Style |
| --- | --- |
| `sharp` | Sharp corners |
| `standard` (default) | Standard corners |
| `round` | Round corners |
<!-- END GENERATED corners -->

Sharp keeps a little rounding so buttons still look like buttons; round never makes a corner bigger than 28 dp. As with fonts, an unknown value loads with standard corners and a warning.

### A complete example

The built-in Midnight theme, under a new id (the built-in ids are reserved):

<!-- BEGIN GENERATED example -->
```json
{
    "format": "swonal-theme",
    "schemaVersion": 1,
    "id": "my-midnight",
    "name": "My Midnight",
    "version": 1,
    "author": "",
    "dark": {
        "canvas": "#050C22",
        "canvasCenter": "#0A193E",
        "surfaceTop": "#E00E1E44",
        "surfaceBottom": "#EB091634",
        "surfaceSolid": "#F00B193B",
        "elevated": "#B8142852",
        "secondaryBar": "#C70E2049",
        "dialog": "#F5081533",
        "textPrimary": "#F5F8FF",
        "textMuted": "#A3B6DE",
        "borderSubtle": "#14CFE0FF",
        "borderTopHighlight": "#29CFE0FF",
        "borderBottomFade": "#0ACFE0FF",
        "gridLine": "#0CCFE0FF",
        "notchTick": "#47CFE0FF",
        "dialIdleCenter": "#F21B3266",
        "dialIdleMid": "#FA0B193B",
        "dialIdleEdge": "#050C22"
    },
    "light": {
        "canvas": "#E0E7F5",
        "canvasCenter": "#F5F8FD",
        "surfaceTop": "#F5FCFDFF",
        "surfaceBottom": "#F0EFF3FB",
        "surfaceSolid": "#F7FCFDFF",
        "elevated": "#D9D3DDF0",
        "secondaryBar": "#E0E6ECF8",
        "dialog": "#F7FCFDFF",
        "textPrimary": "#0B1A3D",
        "textMuted": "#3D4F78",
        "borderSubtle": "#290B1A3D",
        "borderTopHighlight": "#240B1A3D",
        "borderBottomFade": "#380B1A3D",
        "gridLine": "#090B1A3D",
        "notchTick": "#400B1A3D",
        "dialIdleCenter": "#FCFDFF",
        "dialIdleMid": "#EBF0FA",
        "dialIdleEdge": "#D6DFF1"
    },
    "typography": {
        "family": "barlow"
    },
    "shape": {
        "corners": "sharp"
    }
}
```
<!-- END GENERATED example -->

### Limits

<!-- BEGIN GENERATED limits -->
- File size: at most 64 KiB (65536 bytes of UTF-8).
- Name: 1-40 characters; author: up to 60. Spaces at either end don't count; an emoji counts as 2 (lengths are UTF-16 units).
- Library: at most 24 themes per household.
- Built-in ids nobody else can use: `classic`, `graphite`, `midnight`, `high-contrast`.
<!-- END GENERATED limits -->

## The readability checks

Before a theme is stored, and again on the Tonal before it's used, swonal measures the contrast of everything the theme affects, the way the kiosk draws it (translucent colors over what's under them). Contrast is a ratio from 1:1 (invisible) to 21:1 (black on white); 4.5:1 is the usual minimum for normal text (WCAG AA) and 3:1 for large or bold text. If any check fails, the whole theme is rejected, and the Themes page lists every failed check.

<!-- BEGIN GENERATED rules -->
- Text: `textPrimary` and `textMuted` need at least 4.5:1 contrast on every surface: `canvas`, `canvasCenter`, `surfaceTop`, `surfaceBottom`, `surfaceSolid`, `elevated`, `secondaryBar` and `dialog`, and on `elevated` drawn over `surfaceSolid`. Translucent colors are measured as drawn over `canvas`. Raised buttons are also measured across the card gradient (`elevated` over `surfaceTop`, over `surfaceBottom` and between them). The background glows from `canvasCenter` out to `canvas`, so the cards, raised buttons, bars and dialogs (`surfaceTop`, `surfaceBottom`, `surfaceSolid`, `elevated`, `secondaryBar` and `dialog`) are also measured as drawn over `canvasCenter` and over the glow as it fades out, for this text and for the fixed safety colors below. The background has the `gridLine` grid drawn over it, so text drawn directly on the background is also measured on a grid line (over `canvas`, `canvasCenter` and between them): keep `gridLine` faint. Cards, raised buttons, bars, dialogs and the dial aren't measured with a grid line under them.
- Gradients: the background (`canvasCenter` to `canvas`), the cards (`surfaceTop` to `surfaceBottom`) and the dial's disks are measured at their stops and at 7 points between each pair of stops, blended the way the Tonal draws them, because a color between two stops can read worse than both: stops of very different hue (a red and a green, say) blend to a darker color in between, and a see-through stop blends toward its own color even where the stop beside it is opaque. Neighboring stops of similar colors and similar opacity are safe.
- The dial: `textPrimary` (and `textPrimary` at 80% for the unit label) needs 4.5:1 on `dialIdleCenter`, `dialIdleMid` and `dialIdleEdge`. The fixed WEIGHT OFF pill and the amber motor-status pill sit on that disk too, so keep the idle disk about as dark (or light) as the canvas. A translucent idle disk is measured as drawn over the background (`canvas`, `canvasCenter` and between them), with and without each accent's faint glow behind it, and with each accent's full glow behind it, which is still fading out for a moment after the weight goes off.
- Fixed safety colors: the amber warning, red error and green success colors can't be changed, and must stay at 4.5:1 on `canvas`, `surfaceTop`, `surfaceSolid`, `elevated` and `dialog`. The fixed award gold needs 3.0:1 on `dialog`, wherever it sits on the background. In practice: dark surfaces in the dark variant, light ones in the light variant.
- `canvas` must be opaque, with a relative luminance of at most 0.18 in the dark variant and at least 0.18 in the light one.
- The accent is each person's own color, one of: Electric Cyan #00F0FF, Hyper Pink #FF007A, Volt Lime #CCFF00, Blaze Orange #FF5500, Ultra Violet #8B5CF6, Emerald Green #10B981, Crimson Red #EF4444, Dark Blue #1D4ED8. With every one of them, accent-colored text needs 3.0:1 on every surface the text above is measured on (4.5:1 on a selected chip: the accent at 15% on `surfaceTop`, `surfaceBottom` (and the card gradient between them) or `surfaceSolid`, over `canvas`, `canvasCenter` and between them), and on the accent-tinted dial (its center is the accent at 15%, its edge `surfaceSolid`) the weight, the unit label (`textPrimary` at 80%) and the WEIGHT ON pill's label (all through its pulse) need 4.5:1, measured over `canvas`, `canvasCenter` and between them (the dial sits between them), with and without the accent's glow behind the disk at full strength. So keep `textPrimary` near white in the dark variant and near black in the light one, and `surfaceSolid` close to opaque. Where Classic itself falls short of a target with some swatch, that target is 90% of Classic's contrast instead.
- The dial's tick ring (`textMuted` at 34% on `canvas`, on `canvasCenter` and between them) needs at least 90% of Classic's contrast.
- Safe recipe: dark variant: an opaque near-black `canvas`, surfaces a little lighter, `textPrimary` near white, `textMuted` a light grey or tint. Light variant: the mirror image.
<!-- END GENERATED rules -->

The accent swatches every theme is checked with:

<!-- BEGIN GENERATED swatches -->
| Accent swatch | Color | Accent text in light mode |
| --- | --- | --- |
| Electric Cyan | `#00F0FF` | `#078899` |
| Hyper Pink | `#FF007A` | `#8C0B54` |
| Volt Lime | `#CCFF00` | `#719014` |
| Blaze Orange | `#FF5500` | `#8C3714` |
| Ultra Violet | `#8B5CF6` | `#4F3B94` |
| Emerald Green | `#10B981` | `#106B57` |
| Crimson Red | `#EF4444` | `#832E38` |
| Dark Blue | `#1D4ED8` | `#163484` |
<!-- END GENERATED swatches -->

**Custom accents.** A lifter can also pick a custom hex accent instead of a swatch. Themes aren't rejected for those (there are too many), but the Tonal's picker marks themes that read poorly with that lifter's custom accent as "Low contrast", and the Themes page's preview shows the same advice when you preview with your own accent. If your accent is very light or very dark, pick a theme whose surfaces are far from it in lightness.

## Updating, deleting and sharing

- **Updating**: change the theme, raise `version` (for example from 1 to 2), and save it again. A theme with the same id and the same or a lower version is refused, so an old copy of the file can never overwrite a newer one. If you forget, the Themes page offers to save it as the next version. Each Tonal updates within a few seconds; a lifter using the theme sees the new colors at once, and a new font or corner style once the weight is off.
- **Deleting**: on the Themes page, **Delete**. Lifters who picked it see Classic until a theme with that id is uploaded again (with a higher version than the deleted one); their choice is kept. Built-ins can't be deleted.
- **Sharing**: **Download .json** (or **Copy JSON**) and send the file. A theme is plain JSON with colors, a font name and a corner name: no code, no images, no links, nothing that runs. It's at most 64 KiB, and the receiving Tonal checks it before using it. A theme exported from your library is exactly the text that was uploaded.

## Troubleshooting

Messages from the Themes page (and from `POST /api/themes/validate` or `PUT /api/themes/<id>`), and what to do about each:

| Message | What to do |
| --- | --- |
| `not a JSON object` | The text isn't valid JSON, or isn't a single `{ ... }` object. Common causes: words before or after the JSON (like "Here's your theme:"), comments (`//`), a comma after the last item, curly "smart" quotes instead of `"`. Paste only from the first `{` to the last `}`. (The page removes a Markdown code fence around it for you.) |
| `text must not contain a lone surrogate (half of a character pair, as an unpaired escape writes)` | The file has a broken character: half of an emoji or other character written as a `\uD83D`-style escape without its other half. Retype the name or author (an emoji typed directly is fine). |
| `larger than 64 KiB` | A theme is a few KB. The file has something else in it; start from an exported built-in. |
| `format must be "swonal-theme"` | Add `"format": "swonal-theme"` (exactly that). |
| `schemaVersion must be 1` | Add `"schemaVersion": 1`, as a plain number. |
| `id must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit` | Use something like `"forest-night"`: no spaces, capitals, underscores or accents. |
| `id "<id>" belongs to a built-in pack` | `classic`, `graphite`, `midnight` and `high-contrast` are taken. Pick another id. |
| `name must be 1-40 characters` | Give it a name, at most 40 characters (an emoji counts as 2). |
| `name must not contain control or text-direction characters` | Retype the name; it has an invisible character (often from copying text out of a web page). |
| `name must contain a visible character` | The name is only spaces, joiners or variation selectors (invisible characters that change how an emoji looks): type a real name. |
| `version must be a whole number of at least 1` | Use `"version": 1` (or higher), as a plain whole number, not text. |
| `author must be text` | Put the author in quotes, or remove it. |
| `author must be at most 60 characters` | Shorten the author (an emoji counts as 2). |
| `author must not contain control or text-direction characters` | Retype the author; it has an invisible character. |
| `author must contain a visible character` | The author is only spaces, joiners or variation selectors: type a name or leave it out. |
| `dark is required` | Add a `"dark": { ... }` object (it can be `{}` to keep Classic's dark colors). |
| `<variant> must be an object of colors` | `dark` and `light` must be objects like `{"canvas": "#101010"}`, not a list or a single color. |
| `<variant>.<key> must be a #RRGGBB or #AARRGGBB color` | Fix that color: `#` and 6 or 8 hex digits, alpha first. See [Colors](#colors). |
| `typography must be an object` / `typography.family must be text` | Use `"typography": {"family": "barlow"}`. |
| `shape must be an object` / `shape.corners must be text` | Use `"shape": {"corners": "round"}`. |
| `contrast check failed` | Some colors are too close together. The page lists every failed check, like `dark: textMuted on surface top is 3.90:1, needs 4.50:1` (in dark mode, the muted text on the top of cards). Make the text lighter or the surface darker (the opposite in light mode) and check again. `canvas is too light for a dark variant` / `too dark for a light variant` means the background belongs in the other variant. `canvas must be opaque` means the canvas can't be translucent. A line naming an accent (`dark, Hyper Pink: ...`) fails only with that accent swatch. A surface ending in `over the canvas center` (like `dark: textMuted on surface top over the canvas center`) is a translucent card, button, bar or dialog with the background's glow showing through: bring `canvasCenter` closer to `canvas`, or make that surface less see-through. A line about the `engaged disk center` or `edge` (the dial's weight, unit label or WEIGHT ON pill while the weight is on) is measured with the accent's glow behind the dial, over `canvas` and over `canvasCenter`: keep `textPrimary` near white in dark mode (near black in light mode), `surfaceSolid` close to opaque, and `canvasCenter` close to `canvas`. A line about the `idle disk` is measured the same way, with each accent's faint idle glow behind the disk: keep `dialIdleCenter`, `dialIdleMid` and `dialIdleEdge` (nearly) opaque. A line about `accent ink` (accent-colored text and icons, on a surface or on a selected chip) means that surface is too close to that accent: move the surface's lightness away from it, or bring `canvasCenter` closer to `canvas` when the line ends in `over the canvas center`. |
| `typography.family is not a font this app has, so Inter is used` | A warning, not an error: the theme loads with Inter. Use one of the [fonts](#font) if you meant to. |
| `shape.corners is not a corner style this app has, so standard corners are used` | A warning: the theme loads with standard corners. Use one of the [corner styles](#corners) if you meant to. |
| `theme "<id>" is already at version <n>: raise "version" above <n> to replace it` | The library has this theme already. Raise `version` (the page offers to do it), or change the id to keep both. |
| `theme "<id>" was deleted at version <n>: raise "version" above <n> to add it again` | It was deleted; to add it back, raise `version` above the deleted one. |
| `the theme library is full (24 themes): delete one first` | Delete a theme you don't use. |
| `this kiosk gets its themes from the home server: add or delete them there` | The Tonal follows a home server. Open the home server's Companion (`http://<SERVER_IP>:3000/settings?tab=themes`) and make the change there. |
| `the pack's id "<pack>" doesn't match the address's "<url>"` | Only when using the API: the id in the address must match the theme's `id`. |
| `no theme "<id>" in the library` | It's already gone (or the id is mistyped). |
| `Body exceeds max limit` | Only when using the API: the request is too large. A theme is at most 64 KiB. |
| `body must be a JSON object with the theme pack's JSON text in "json"` | Only when using the API: send `{"json": "<the theme file's text>"}` with `Content-Type: application/json`. |

On the Tonal, a library theme it can't use shows as "Couldn't load: <reason>" in the picker and can't be picked; the reason is one of the messages above.

## For contributors

The kiosk is the authority: it checks every theme with its own codec before using it, whatever the server said. The home server has a TypeScript port that must accept exactly what the kiosk accepts, with the same messages.

| What | Kiosk (Kotlin, `packages/android-kiosk/app/src/main/java/com/swonal/kiosk/theme/`) | Home server (TypeScript, `packages/server-app/src/server/themes/`) |
| --- | --- | --- |
| Color keys, built-in packs | `ThemePack.kt` | `themePackConstants.ts` (mirrors `constants.json`) |
| Parsing and the format rules | `ThemePackCodec.kt`, `StrictJson.kt` | `themePackCodec.ts`, `strictJson.ts` |
| The readability checks | `ThemeContrast.kt` (`ThemePackValidator`), `DialLook.kt` | `themePackCodec.ts` (`validatorFailures`) |
| Fonts and corners | `ThemeFontFamily.kt`, `SwonalFonts.kt` | constants only |
| The library and its API | `ThemeLibrary.kt`, the embedded server | `themeLibrary.ts`, `routes/themeRoutes.ts` |

The Companion's Themes page is `packages/server-app/src/client/src/components/ThemesPanel.tsx` (and `ThemePreview.tsx`), with its logic in `utils/themeLibraryApi.ts`, `utils/themeEntries.ts` and `utils/themePreview.ts`. It previews with the TypeScript codec's color math. The built-ins, the AI prompt and `descriptions.json` reach it through `src/client/src/generated/themeAssets.ts`, a mirror `generate-docs.mjs` writes, so nothing outside `packages/server-app` is read when it's built.

**Shared files** (`packages/theme-packs/`, see its README):

- `constants.json` and `builtins/*.json` are generated from the Kotlin source by the kiosk's `ThemePackSharedFilesTest`; `fixtures/` (made by `make-fixtures.py`) and `fixtures/results.json` (the Kotlin codec's answers) keep the two codecs in step; `contract/` holds the library API's contract cases, run against both servers.
- `descriptions.json` (hand-written) says what each color key paints. `generate-docs.mjs` turns it and `constants.json` into `theme-pack.schema.json`, the GENERATED parts of `ai-prompt.md` and this guide, and the Companion's mirror `packages/server-app/src/client/src/generated/themeAssets.ts`. server-app's `tests/themeDocs.test.ts` fails when they're stale, or when a color key isn't described.

After changing the codec, a key, a built-in, a font or a corner style:

```bash
# from packages/android-kiosk: regenerate constants.json, builtins/ and fixtures/results.json
UPDATE_THEME_PACK_FILES=1 ./gradlew :app:testDebugUnitTest --tests '*ThemePackSharedFilesTest' --tests '*ThemePackParityTest'
# from the repo root: the schema, the prompt, this guide's tables and the Companion's mirror
node packages/theme-packs/generate-docs.mjs
# from packages/server-app: the port, the docs and the Companion's checks
npx vitest run tests/themePackParity.test.ts tests/themeDocs.test.ts tests/themesPanel.test.ts
```

**Adding a color key**: add it to `ThemeColorKey` and both Classic variants in `ThemePack.kt`, draw it somewhere, and add any check it needs to `ThemeContrast.kt`; regenerate; mirror it in `themePackConstants.ts` (and the validator, if it's checked); describe it in `descriptions.json`; regenerate the docs; draw it in the Companion's preview (`components/ThemePreview.tsx`) and label it in `docs/themes-screen-map.svg`.

**Adding a built-in**: add it to `ThemePacks` in `ThemePack.kt` (its id becomes reserved), make sure it passes the readability checks in both variants with every swatch (`ThemePacksTest`), regenerate the shared files, and update the reserved id list in `themePackConstants.ts`. The Companion lists every file in `builtins/` by itself.

**Adding a font**: it has to be under the SIL Open Font License (or similar) and come as static weights (the Tonal runs Android 6, which has no variable fonts).

1. Add the TTFs to `packages/android-kiosk/app/src/main/res/font/` (`<family>_<weight>.ttf`), the license to `packages/android-kiosk/licenses/fonts/` and a line to its `SOURCES.txt`.
2. Add the family to `ThemeFontFamily` with its weight table; a missing weight falls back to the nearest one, heavier on a tie.
3. `ThemeFontsTest` measures it against Inter: it fails if any role is more than 5% wider (text sized for Inter would be cut off) or its line box more than 10% taller. Text sizes are never changed by a theme, so a font has to fit.
4. For the Companion's preview, add a Latin subset as WOFF2 (400 and 700) to `packages/server-app/src/client/public/fonts/theme-preview/` with its license, and an `@font-face` in `index.css`. The README there has the `pyftsubset` command. The page falls back to a system font for any family it has no file for.
5. Regenerate the shared files and the docs.
