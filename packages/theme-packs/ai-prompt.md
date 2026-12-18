<!--
  The prompt behind the Companion's "Copy AI prompt" button (Settings → Profiles → Themes); docs/THEMES.md links here.
  Edit the prose freely. The parts between BEGIN / END GENERATED markers come from constants.json and
  descriptions.json: after changing those, run `node packages/theme-packs/generate-docs.mjs`.
  The Companion copies this file without its HTML comments.
-->
Please design a color theme ("theme pack") for swonal, the software on my Tonal home gym's touchscreen. The look I'd like:

[DESCRIBE THE LOOK HERE, for example: "deep forest green with warm cream text, calm, round corners"]

Reply with the theme as one JSON object in a single code block and nothing else. I'll paste it into swonal, which checks it and tells me if anything fails. If I paste an error message back, fix the theme and reply with the whole corrected JSON.

## Format

<!-- BEGIN GENERATED fields -->
- `"format": "swonal-theme"` and `"schemaVersion": 1`, exactly.
- `"id"`: 1-40 characters: lowercase letters, digits and dashes, starting with a letter or digit. Not `classic`, `graphite`, `midnight` or `high-contrast` (those are the built-ins).
- `"name"`: 1-40 characters (an emoji counts as 2), shown in the theme picker.
- `"version"`: a whole number, at least 1. Start at 1; raise it for every change to a theme that's already loaded.
- `"author"`: optional, up to 60 characters (an emoji counts as 2).
- `"dark"`: required, an object of colors for dark mode. `"light"`: optional, the same keys for light mode (without it, light mode shows the default light colors).
- `"typography": {"family": "…"}` and `"shape": {"corners": "…"}`: optional, see below.
- Colors are text: `#RRGGBB` (opaque) or `#AARRGGBB` with the alpha FIRST: `#80FFFFFF` is white at 50%. Not `#RRGGBBAA`, `rgb()` or color names.
- Plain JSON: no comments, no trailing commas. At most 64 KiB.
<!-- END GENERATED fields -->

## Color keys

Each variant (`dark`, `light`) can set any of these keys; a key left out keeps the default (Classic) color. Don't invent other keys: unknown keys are ignored.

<!-- BEGIN GENERATED color-keys -->
- `canvas`: The screen background behind everything, and the base every translucent color is drawn over. Must be opaque. Dark in the dark variant, light in the light one.
- `canvasCenter`: The soft glow at the top center of the background: a radial gradient from this color out to canvas.
- `surfaceTop`: The top of the main cards' vertical gradient: the top bar, the exercise card and the set controls.
- `surfaceBottom`: The bottom of the main cards' gradient.
- `surfaceSolid`: Solid panels and popups (quick preferences, the web page frame), and the outer edge of the dial's disk while the weight is on.
- `elevated`: Raised buttons, pills and chips (icon buttons, the weight steppers, profile pills that aren't active), and the dial's outer track ring.
- `secondaryBar`: Secondary bars, such as the music dock at the bottom of the workout screen.
- `dialog`: Dialog and sheet backgrounds (Settings, the workout library, summaries, the screen sleep warning).
- `textPrimary`: Main text: titles, labels, numbers, and the dial's weight number and unit label.
- `textMuted`: Secondary text: hints, captions, subtitles, and (faded) the dial's tick ring and idle progress arc.
- `borderSubtle`: Thin outlines around cards, buttons and the dial's disk, and the sides of beveled surfaces.
- `borderTopHighlight`: The lit top edge of beveled cards, bars and dialogs.
- `borderBottomFade`: The shaded bottom edge of beveled cards, bars and dialogs.
- `gridLine`: The faint grid on the background (small crosses in dark mode, lines in light mode) and chart grid lines in History.
- `notchTick`: Center marks on sliders, such as the form symmetry slider's middle line.
- `dialIdleCenter`: The center of the load dial's disk while the weight is off (a radial gradient: center, mid, edge).
- `dialIdleMid`: The middle ring of the idle dial disk's gradient.
- `dialIdleEdge`: The outer edge of the idle dial disk's gradient.
<!-- END GENERATED color-keys -->

## Font and corners

They apply to both variants. Only these values work:

<!-- BEGIN GENERATED choices -->
- Font (`typography.family`): `inter` (Inter), `atkinson-hyperlegible-next` (Atkinson Hyperlegible), `barlow` (Barlow). Default `inter`.
- Corners (`shape.corners`): `sharp`, `standard`, `round`. Default `standard`.
<!-- END GENERATED choices -->

## Readability rules

swonal rejects the whole theme if any check fails, so keep the contrast generous:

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

## What a theme can't change

There are no keys for these, on purpose: the accent color (each person picks their own), the warning, error and success colors, the load dial's WEIGHT ON / WEIGHT OFF pill, and the fonts of the dial and the safety banners. Design around them.

## Example

The built-in Midnight theme, under a new id. Use your own id, name and colors.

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
