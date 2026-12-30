# Layouts

> **Work in progress.** The app arranges the workout screen from a layout file: rows of modules above and below the dial, in columns, with optional modules left out. It doesn't draw panels, the sides of the dial, a layer behind it, a low dial, other versions of a module (except the `modes` row) or Free Lift differences yet, and there is no way to load your own. Names and details can still change. Tell us what's missing or wrong.

A **layout** decides what is on the workout screen, where it sits, and when it shows. It's a small text file (JSON) with no code in it, so it's safe to share. A **skin** decides how things look: colors, fonts, corners, borders. Any skin works with any layout. Skins build on the [theme packs](https://github.com/brombomb/swonal-ui/blob/main/docs/THEMES.md) swonal already has.

- [The idea in one minute](#the-idea-in-one-minute)
- [Areas](#areas)
- [Moments](#moments)
- [Modules](#modules): what you can put on the screen, and what's required
- [Dial styles](#dial-styles)
- [The file](#the-file)
- [Something you want is missing?](#something-you-want-is-missing)
- [What a layout can't do](#what-a-layout-cant-do)
- [How the shared designs would fit](#how-the-shared-designs-would-fit)
- [Open questions](#open-questions)

## The idea in one minute

1. The screen has named **areas**.
2. You put **modules** (rep count, demo, rest timer...) into areas.
3. You can change what an area shows at each **moment**: getting ready, lifting, logging, resting.
4. The app checks the file before using it, and says in plain words what's wrong.

Weight, rep counting, saving and safety stay in one shared place in the app. A layout never talks to the motor. Each lifter's own show and hide settings stay, on top of the layout they pick.

## Areas

```text
+--------------------------------+
| top                            |  a bar: lifter, menu, status
+--------------------------------+
|                                |
|   upper                        |  rows of modules
|                                |
|e     +------------------+     e|
|d     |                  |     d|  edges: both sides of the dial
|g left|       dial       |rightg|  left, right: beside the dial
|e     |                  |     e|
|s     +------------------+     s|
|                                |
|   lower                        |  rows of modules
|                                |
+--------------------------------+
| bottom                         |  rows: heart rate, music, volume
+--------------------------------+
  back: behind everything
```

- `top` is one bar. Its modules sit side by side.
- `upper`, `lower` and `bottom` hold **rows**, from top to bottom. A row is one module, or up to three columns side by side. A column is one module, or several under each other.
- `left` and `right` hold modules under each other.
- `edges` holds one module that draws on both sides of the dial, such as the cable bars.
- `dial` sits in the `middle` or `low` on the screen. It keeps its place and size at every moment.
- `back` is behind everything: the skin's background, or the exercise demo filling the screen. You set how much it's dimmed. Text on top of it gets a dark panel or fade so it stays readable.

**Why set areas, and not anything anywhere?** With free placement nobody could check every combination for overlaps, tiny text or a covered dial. With areas the app can. A drag-and-drop editor can still come later: you'd drag modules into these areas, and it would save the same file.

## Moments

| Moment | When |
|---|---|
| `setup` | Weight off, and the arms aren't known to be in place for this move |
| `ready` | Weight off, the arms in place, nothing counted yet |
| `lifting` | Weight on, or the app can't tell |
| `set` | Weight off, with reps waiting to be logged (also timed and off-Tonal moves) |
| `rest` | The rest timer is running or has just run out |

You describe the screen once, then only what's different at a moment. A file without `setup` shows its `ready` screen there, and `setup` requires what `ready` does. Rows that take each other's place share a spot, as tall as the tallest of them, so nothing else shifts when the weight comes on.

**Setup, so far.** The app draws one difference between `setup` and the other moments: `arm-setup` in `setup`, in the place `demo` has at the others. Any other difference at `setup` can't be drawn yet.

```text
"areas":   { "upper": [["exercise", ["demo", "attachment"]]] },
"moments": { "setup": { "upper": [["exercise", ["arm-setup", "attachment"]]] } }
```

The two share one space of the arm setup's size, so nothing else on the screen moves. There the demo is its video or picture alone.

- The demo comes once the arms have read right for a second (both arms, or the working one on a one-arm move).
- The arm setup comes back at once when an arm leaves its target or unlocks, or when the readings stop.
- With the weight on, the space keeps what it shows.
- A tap on the demo brings the arm setup back until the next exercise or lifter.
- Without a demo for the exercise, or with **Form Demo Video** off in the lifter's settings, the arm setup stays.
- A move done off the Tonal has no arm target, so its demo shows right away.

**When it gets tight:** a row with only optional modules may fold away, so the dial stays large enough. That is how the workout screen works today. There the routine progress card goes first; in a layout with rows of its own it is one of the last, after "up next", records and "last time". A row with a required module never folds, so those have to fit.

Free Lift can have its own differences too, for example session history where a routine shows what's next.

## Modules

**Levels**

- **On screen:** must be on the screen itself at the moments listed. Optional at the others.
- **Reachable:** must be on screen or one tap away, in a [panel](#panels), at the moments listed. That is whenever the weight is off, and for `weight-steps` also while lifting, so you can always go lighter.
- **Optional:** use it or leave it out.

### Required

<!-- GENERATED:required -->
| Module | Shows | Level | Areas | Smallest size (dp) |
| --- | --- | --- | --- | --- |
| `exercise` | Exercise name, set number, target | On screen: `setup`, `ready`, `lifting`, `set` | `upper`, `lower`, `bottom` | 300 x 110 |
| `reps` | Reps done, and −1/+1 to correct them after the set | On screen: `lifting`, `set` | `upper`, `lower`, `bottom` | 360 x 68 |
| `log-set` | Complete & Log Set, and stopping the automatic log | On screen: `set` | `upper`, `lower`, `bottom` | 244 x 52 |
| `rest` | Rest countdown, +15 s, skip | On screen: `rest` | `upper`, `lower`, `bottom` | 360 x 56 |
| `weight-steps` | −5, −1, +1, +5 | Reachable: always | `upper`, `lower`, `bottom` | 440 x 54 |
| `modes` | Standard, Eccentric, Chains, Smart Flex, Spotter, Burnout, and the mode's percentage | Reachable: `setup`, `ready`, `set`, `rest` | `upper`, `lower`, `bottom` | 300 x 218, 490 x 114 |
| `attachment` | Bar, Handles, Rope, Straps | Reachable: `setup`, `ready`, `set`, `rest` | `upper`, `lower`, `bottom` | 280 x 48 |
| `navigate` | Previous, next, routines and exercises, and today's routine | Reachable: `setup`, `ready`, `set`, `rest` | `upper`, `lower`, `bottom` | 320 x 40 |
| `finish` | Finish the workout | Reachable: `setup`, `ready`, `set`, `rest` | `upper`, `left`, `right`, `lower`, `bottom` | 96 x 52 |
| `lifter` | Who's lifting, switching, and taking turns | Reachable: `setup`, `ready`, `set`, `rest` | `top` | 220 x 48 |
| `status` | Whether the Tonal is connected | Reachable: `setup`, `ready`, `set`, `rest` | `top` | 40 x 48 |
| `menu` | Calendar, phone, friends, history, settings | Reachable: `setup`, `ready`, `set`, `rest` | `top` | 330 x 48 |
<!-- /GENERATED:required -->

`modes` comes in two versions: `buttons` (the usual block, two by two) and `row` (all six in one line, with a "+" before the assists).

**Warnings are not modules**, and neither is the dial. The app draws the warnings itself, on top, in every layout (safety cutout, motor not answering, start point moved, and so on). They never cover or move the dial: they float over the rows above it. A screen with rows of its own therefore keeps those rows at least as tall as all the warnings together (340 dp), and can't have the rest timer, reps, log set or finish starting within that height. The dial has its [own part](#dial-styles) in the file.

### Optional

<!-- GENERATED:optional -->
| Module | Shows | Versions | Areas | Smallest size (dp) |
| --- | --- | --- | --- | --- |
| `demo` | Exercise video or picture | `card` | `upper`, `lower`, `bottom` | 330 x 200 |
| `cable-bars` | How far each cable is pulled | `bars` | `edges` | 100 x 220 |
| `arm-setup` | Where the arms should be | `diagram` | `upper`, `lower`, `bottom` | 280 x 102 |
| `last-time` | What you did last time | `line` | `upper`, `lower`, `bottom` | 240 x 20 |
| `records` | Personal record, and "ready for more weight" | `line` | `upper`, `lower`, `bottom` | 240 x 34 |
| `symmetry` | Left/right balance | `bar` | `upper`, `lower`, `bottom` | 300 x 65 |
| `speed` | Lifting speed and fatigue | `card` | `upper`, `lower`, `bottom` | 300 x 65 |
| `up-next` | The next exercise | `card`, `compact` | `upper`, `lower`, `bottom` | 240 x 50, 240 x 32 |
| `progress` | Blocks, rounds and sets done and left | `full`, `compact` | `upper`, `lower`, `bottom` | 360 x 150, 360 x 36 |
| `program` | Where you are in a program | `strip` | `upper`, `lower`, `bottom` | 360 x 56 |
| `heart-rate` | Heart rate from a wearable | `button` | `upper`, `lower`, `bottom` | 240 x 48 |
| `music` | What's playing, and controls | `bar` | `upper`, `lower`, `bottom` | 480 x 48 |
| `audio` | Volume and Voice | `bar`, `button` | `bar`: `upper`, `lower`, `bottom`; `button`: `top` | 480 x 48, 48 x 48 |
| `coach` | AI coach | `bar` | `upper`, `lower`, `bottom` | 360 x 48 |
<!-- /GENERATED:optional -->

Some modules decide for themselves when they have something to show: music only while something plays, the coach only once it's set up, the program strip only in a program, the routine progress card only in a routine. A layout can't pick the `compact` version of `progress` yet; each lifter can, in Settings. A layout gives them a spot, not a rule.

### Not in the app yet

You can't use these in a file yet. *PR* means someone has built it. *Idea* means nobody has, as far as we know.

| Module | Shows | Status |
|---|---|---|
| `arm-setup`, more versions | Dots (#438), a wave (#448), a setup video (ei8htb8ll) | PR, Idea |
| `symmetry`, on the dial | Left/right balance as an arc (#455, #458) | PR |
| `speed`, as numbers | Three numbers (#458) | PR |
| `heart-rate`, small | Only the number | Idea |
| `music`, small | Cover and title | Idea |
| `progress`, more versions | A thin line (#455), also in #458 | PR |
| `set-graphs` | Range and speed through the set (#455) | PR |
| `session-history` | Sets logged so far in Free Lift (#458) | PR |
| `rep-power` | One bar per rep, like the stock app (kudy) | Being built |
| `muscle-map` | Muscles worked today | Idea |
| `compare` | This set next to last time's | Idea |

### Panels

A `panel` is a button that opens other modules, for example a "Modes" button next to the dial. Any Reachable or Optional module can go in one.

- A panel **never covers the dial or a warning**. That way a panel can stay usable mid-set. Today you can change the weight and the mode while the weight is on.
- It's one tap, never two: no panel inside a panel.
- A button can go in any area except `edges`.
- `cable-bars` and the `audio` button can't go in a panel.

## Dial styles

A layout picks a dial by name.

<!-- GENERATED:dials -->
| Style | What it's like |
| --- | --- |
| `classic` | Today's dial, with the WEIGHT ON/OFF pill |
<!-- /GENERATED:dials -->

More are planned: #455's dial (tap the middle for on/off, drag the ring to set the weight), and a small one with − and + built in, for screens with a large video.

**A file can't bring its own dial.** The dial turns a motor on and off, so every style is app code that's reviewed and tested on a real Tonal. Every style has to:

- show clearly whether the weight is on, off or unknown
- turn the weight off with one tap, also when its state is unknown
- guard against turning it on by accident
- stay at least as large as today's smallest dial (220 dp, about a quarter of the screen's width)

## The file

A calm screen with the demo behind everything and a low dial:

```json
{
  "format": "swonal-layout",
  "schemaVersion": 1,
  "id": "big-demo",
  "name": "Big demo",
  "author": "kudy",
  "version": 1,
  "dial": { "style": "classic", "place": "low" },
  "areas": {
    "back": { "show": "demo", "dim": 20 },
    "top": ["lifter", "menu", "status"],
    "upper": ["exercise"],
    "right": [
      { "panel": "Modes", "opens": ["modes", "attachment"] }
    ],
    "lower": ["weight-steps", ["navigate", "finish"]],
    "bottom": ["heart-rate", "music", "audio"]
  },
  "moments": {
    "ready": { "upper": ["exercise", ["arm-setup", "last-time"]] },
    "lifting": { "upper": ["exercise", "reps"], "edges": "cable-bars", "right": [] },
    "set": { "upper": ["exercise", ["reps", "log-set"]], "back": { "show": "demo", "dim": 60 } },
    "rest": { "upper": ["rest", "up-next"], "back": { "show": "demo", "dim": 60 } }
  },
  "freeLift": {
    "areas": { "lower": ["weight-steps", ["navigate", "finish"], "records"] }
  }
}
```

Today's screen is a file too: [`standard.json`](../packages/android-kiosk/app/src/main/assets/layouts/standard.json). The app has a second one, [`flow.json`](../packages/android-kiosk/app/src/main/assets/layouts/flow.json): the routine progress card on top, the exercise beside the arm setup and attachment, the modes in one row and everything else under the dial. The demo takes the arm setup's place once the arms are right. **Settings > Workout Screen > Layout** switches between the two for the whole kiosk.

- A module is its name, or an object when you want a certain `version`.
- **Lists:** in `upper`, `lower` and `bottom`, each entry is a row. `["reps", "log-set"]` is a row of two. `[["exercise", "last-time"], "demo"]` is a row of two columns, with two modules under each other in the first.
- A moment replaces the areas it names and leaves the rest alone. An empty list (`[]`) clears an area.
- `freeLift` can have `areas` and `moments`. They're put into the layout first, so at a moment the moment still wins.
- `dim` goes from 0 (clear) to 100 (black).
- In this example the Modes panel is gone while lifting. That's allowed, because modes only have to be reachable with the weight off.

### What the checker says

A file with a mistake is refused, with a reason you can act on:

> At `rest`, `modes` and `attachment` can't be reached. Your `rest` moment replaces the area `right`, which held the Modes panel. Put the panel in another area, or add it to `right` for that moment.

It lists every mistake it finds: first those in the names and the shape of the file, and once those are right, the rest. It checks that:

- names and versions exist, and each module can go in that area
- required modules are there at their moments, and no module is there twice
- rows fit side by side, and the rows with required modules leave the dial large enough
- the file is plain JSON without comments, at most 32 KiB

A name this swonal doesn't know refuses the file, so nobody gets half a screen. If a layout uses something newer, update swonal. The other way round won't be a problem: when a later swonal adds a required module, `schemaVersion` will go up, and in older layouts the app will put the module in its usual spot instead of refusing them.

**Changing to another layout will only happen while the weight is off.** If you pick one mid-set, it waits.

## Something you want is missing?

1. **Look for a version first.** If the module exists but you want it drawn differently (a ring instead of a number), ask for or build a new version of it. That's much less work than a new module.
2. **Not a coder, or no time?** Open an issue with a sketch, what it should show, and at which moments. If it needs a number swonal doesn't have yet, say so.
3. **Building it yourself?** Leave a note on the issue so nobody does it twice, then open a PR with:
   - an entry in the module list ([`LayoutModule.kt`](../packages/android-kiosk/app/src/main/java/com/swonal/kiosk/layout/LayoutModule.kt)): name, level, versions, the smallest size it can still be read at, which areas it fits, and the views it draws
   - the view, for Android 6, with colors and fonts **only from the skin**
   - what it does when there's nothing to show
   - no direct motor commands: buttons use the same shared actions as the rest of the app
   - tests, and screenshots at each size in light and dark, with the weight on and off

   You don't have to try it in every layout, only at every size it says it supports.
4. **New required modules, dial styles and areas** affect everyone's layouts. Please discuss those first.

The module tables above are generated from that list, and a test fails if they don't match. To update them, run this in `packages/android-kiosk`:

`UPDATE_LAYOUT_DOCS=1 ./gradlew :app:testDebugUnitTest --tests '*LayoutGuideTest'`

## What a layout can't do

- Remove, cover or shrink the dial too far, or hide a warning
- Send anything to the motor, or change how weight, reps or logging work
- Contain code, web links or its own fonts
- Change pages outside the workout screen, such as home, program browsing, history or the workout summary. Skins color those, but they stay normal app code for now.

## How the shared designs would fit

This is our reading of them, on paper. Corrections are welcome, especially from the people who made them.

| Design | Dial | What changes by moment | Also needs |
|---|---|---|---|
| Today's screen | `classic`, middle | Rest timer takes the place of balance and speed | Nothing: it's the first layout |
| #455 | `tap`, middle | Demo, then reps, then log set, then rest, all above the dial | `set-graphs`; its home, "Who's lifting?" and taking turns stay app code |
| #458 | `classic` with the balance arc, middle | Rest gets its own screen | Its controls panel moved so it doesn't cover the dial; its pages stay app code |
| taylor.3214's mockups | `buttons`, low | Arm guide, then cable bars; modes open beside the dial | Full-screen demo, `rep-power`, `muscle-map`, and a `log-set` button, which we don't see in the mockups |
| Dashboard Studio | Its own, low | Arm guide only while getting ready | Its 9 slots map to `upper`, `left`, `right` and `lower`; its tray becomes panels |

## Open questions

1. Is anything missing that your design needs?
2. Are the required levels right? Today the weight buttons, mode buttons and cable bars can't be hidden or moved at all. This would loosen that.
3. Can the Tonal's tablet play a full-screen demo smoothly while showing live numbers? This has to be tried on a real one.
4. Should layouts also cover the web kiosk, or only the Tonal's own screen to begin with?
5. Where should shared layouts live? A folder in the repo is the simplest start, checked automatically on every PR.
