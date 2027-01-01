# Layouts

> **Work in progress.** The app arranges the workout screen from a layout file: rows of widgets and [panels](#panels) above and below the dial, in columns, with optional widgets left out. It doesn't draw the sides of the weight control, a layer behind it, a weight control that isn't `classic` and `middle`, other versions of a widget (except the `modes` row) or Free Lift differences yet, and there is no way to load your own yet; you can pick one of the two built-in layouts in Settings. Names and details can still change. Tell us what's missing or wrong.
>
> In this guide, **Today** means the workout screen has it now. **Planned** means it doesn't yet.

A **layout** decides what is on the screen, where it sits, and when it shows. It's a small text file (JSON) with no code in it, so it's safe to share. A **theme** decides how things look: colors, fonts, corners, borders. Any theme works with any layout.

## Three kinds of add-ons

Unknown code has no place on a machine whose motors pull 200 lb. So add-ons come in three tiers.

| Tier | What it controls | Format | How it ships | Status |
|---|---|---|---|---|
| **Themes** | Colors, fonts, corners | JSON ([THEMES.md](https://github.com/brombomb/swonal-ui/blob/main/docs/THEMES.md)) | Over the air, checked by the app | Today |
| **Layouts** | Which screens and widgets show, where, and when | JSON (this guide) | Over the air, checked by the app | Two built in today; your own planned |
| **Widgets and plugins** | New visuals, outside services | App code reviewed in a PR; later read-only widgets in JSON; optional adapters | PRs, later a marketplace | Planned |

## Contents

- [The idea in one minute](#the-idea-in-one-minute)
- [Screens and moments](#screens-and-moments)
- [When a widget is seen](#when-a-widget-is-seen)
- [Areas](#areas)
- [The weight control](#the-weight-control)
- [Widgets](#widgets): what you can put on the screen, and what's required
- [The file](#the-file)
- [Looking ahead](#looking-ahead)
- [Something you want is missing?](#something-you-want-is-missing)
- [What a layout can't do](#what-a-layout-cant-do)
- [How the shared designs would fit](#how-the-shared-designs-would-fit)
- [Open questions](#open-questions)

## The idea in one minute

1. A layout describes one or more **screens**. Only `workout` is used so far.
2. A screen has named **areas**, and on `workout` the **weight control**.
3. You put **widgets** (rep count, demo, rest timer...) into areas, or one tap away in a **panel**.
4. You can change what an area shows at each **moment**: setting up, ready, lifting, logging, resting. A widget can also have a rule for [when it is seen](#when-a-widget-is-seen).
5. The app checks the file before using it, and says in plain words what's wrong.

Weight, rep counting, saving and safety stay in one shared place in the app. A layout never talks to the motor. Each lifter's own show and hide settings stay, on top of the layout they pick.

## Screens and moments

Some lifters like today's single screen with menus. Others want pages: who's lifting, pick a workout, lift, see the summary. The format has room for both.

- **Screens** say where you are in the app: `profile`, `home`, `workout`, `summary`. Only `workout` is read. The others are accepted and ignored, with a warning.
- **Moments** say what is going on inside `workout`.

| Moment | When |
|---|---|
| `setup` | Weight off, and the arms aren't known to be in place for this move |
| `ready` | Weight off, the arms in place, nothing counted yet |
| `lifting` | Weight on, or the app can't tell (unknown or old readings, or a fault) |
| `set` | Weight off, with reps waiting to be logged (also timed and off-Tonal moves) |
| `rest` | The rest timer is running or has just run out |

The usual order is below. `setup` is skipped when the arms are already in place, or the move doesn't use them.

```text
  [ setup ] --(arms locked)--> [ ready ] --(weight on)--> [ lifting ]
      ^                                                        |
      |                                                  (weight off)
      |                                                        v
  (next move, or            [ rest ] <--(logged)----------- [ set ]
   the arms move)              |
      +------------------------+------(same spot, next set)--> [ ready ]
```

**When two are true at once:**

1. `lifting` wins, also when the app can't tell. Nothing hides what you need while the weight may be on.
2. Then `set`. Reps waiting to be logged keep it, so `log-set` stays on screen if you unlock an arm.
3. Then `setup`. It wins over `ready`, and can bring up the arm guide during a rest.

You describe the screen once, then only what's different at a moment. A file without `setup` shows its `ready` screen there, and `setup` requires what `ready` does. Rows that take each other's place share a spot, as tall as the tallest of them, so nothing else shifts when the weight comes on.

**Setup, so far.** The app draws one difference between `setup` and the other moments: `arm-setup` in `setup`, in the place `demo` has at the others. Any other difference at `setup` can't be drawn yet.

```text
"areas":   { "upper": [["exercise", ["demo", "attachment"]]] },
"moments": { "setup": { "upper": [["exercise", ["arm-setup", "attachment"]]] } }
```

The two share one space of the arm setup's size, so nothing else on the screen moves. There the demo is its video or picture alone.

- The demo comes once the arms have read right for a second (both arms, also on an alternating move, or the working one on a one-arm move).
- The arm setup comes back at once when an arm leaves its target or unlocks, or when the readings stop.
- With the weight on, the space keeps what it shows. One exception: if the arms already read right and only that second is still running, the demo still comes.
- A tap on the demo brings the arm setup back until the next exercise or lifter.
- Without a demo for the exercise, or with **Form Demo Video** off in the lifter's settings, the arm setup stays.
- A move done off the Tonal has no arm target, so its demo shows right away.

**When it gets tight:** a row with only optional widgets may fold away, so the weight control stays large enough. That is how the workout screen works today. There the routine progress card goes first; in a layout with rows of its own it is one of the last, after "up next", records and "last time". A row with a required widget never folds, so those have to fit.

Free Lift can have its own differences too, for example session history where a routine shows what's next.

**Planned:** when a layout has more screens than `workout`, the weight coming on (or an unknown state) on any of them will bring up WEIGHT OFF at once.

## When a widget is seen

**Today.** A moment says which part of the set you're in. `when` is one more yes or no on top, for one widget.

```text
"lower": [[{ "widget": "symmetry", "when": "even-lift" }, "speed"]]
{ "widget": "up-next", "when": ["arms-off", "arms-moving"] }
```

With a list, **any** of them is enough.

<!-- GENERATED:conditions -->
| Condition | Holds when |
| --- | --- |
| `arms-off` | The arms aren't known to be in place for this move, as in the `setup` moment. Also with no live reading. Not on a move done off the Tonal |
| `arms-moving` | An arm reads unlocked. Not without a live reading |
| `even-lift` | The move works both arms together: not alternating, not one side at a time, not off the Tonal. Also when no exercise is picked |
<!-- /GENERATED:conditions -->

- A widget that isn't seen can't be tapped or read out. **Its room stays**, so nothing moves or changes size. A row with a card keeps its card.
- `when` only works on optional widgets that sit in `upper`, `lower` or `bottom`. Anywhere else it is ignored, and the widget is shown. It can't hide the weight control or a warning.
- A lifter's own setting to hide a card still wins.
- `arms-off` waits as the `setup` moment does: the arms have to read right for a second before the widget goes. It comes back at once.
- A widget has one rule. If a file gives it different ones in different places or moments, that isn't drawn yet, and it is always shown.
- An older swonal that passes over unknown keys on a widget opens such a file, and shows the widget all the time.

**Planned:** more conditions, such as a rest that has run out or a button that shows and hides a group, "not" and "all of".

## Areas

```text
+--------------------------------+
| top                            |  a bar: lifter, menu, status
+--------------------------------+
|e                              e|
|d   upper                      d|  rows of widgets
|g                              g|
|e     +------------------+     e|  edges: the outer margins, both sides
|s     |                  |     s|
| left |  weight control  | right|  left, right: beside the weight control
|      |                  |      |
|      +------------------+      |
|   lower                        |  rows of widgets
+--------------------------------+
| bottom                         |  rows: heart rate, music, volume
+--------------------------------+
  back: behind everything
```

- `top` is one bar. Its widgets sit side by side.
- `upper`, `lower` and `bottom` hold **rows**, from top to bottom. A row is one widget, or up to three columns side by side. A column is one widget, or several under each other.
- `left` and `right` hold widgets under each other.
- `edges` holds one widget drawn along both outer margins, such as the cable bars. It never overlaps `left` or `right`.
- `back` is behind everything: the theme's background, or the exercise demo filling the screen. You set how much it's dimmed. Text on top of it gets a panel or fade so it stays readable, in light and dark themes.

**Why set areas, and not anything anywhere?** With free placement nobody could check every combination for overlaps, tiny text or a covered WEIGHT OFF. With areas the app can. A drag-and-drop editor can still come later: you'd drag widgets into these areas, and it would save the same file.

## The weight control

The weight control shows the weight and turns it on and off. It isn't a widget you place in an area. Its code is reviewed and ships with the app, so **a file can't bring its own**. A layout picks how it looks:

<!-- GENERATED:styles -->
| Style | What it's like | Status |
| --- | --- | --- |
| `classic` | Today's dial, with the WEIGHT ON/OFF pill | Today |
| `tap` | Tap the middle for on/off, drag the ring to set the weight | Planned (#455) |
| `buttons` | A small dial with − and + built in | Planned |
| `numeric` | No ring: a big weight number and an ON/OFF control | Planned |
| `bar` | A low strip with the weight and ON/OFF | Planned |
<!-- /GENERATED:styles -->

| Key | Values | Today |
|---|---|---|
| `style` | one of the styles above | `classic` |
| `place` | `middle`, `low`, or `bar` (only for the `bar` style) | `middle` |
| `surface` | `solid` (the default), or `translucent` to let a video show through | `solid` |
| `inside` | `none` (the default), `symmetry`, `rep-power` or `tempo`: a passive picture behind the number | `none` |

The file check reads all of these names. Everything but `classic`, `middle`, `solid` and `none` is **not drawn yet**: the app then keeps today's screen and logs why.

**Every style has to:**

- show clearly whether the weight is on, off or unknown
- turn the weight off with one tap, also when its state is unknown
- guard against turning it on by accident
- keep a large WEIGHT OFF target that no panel, popup or warning covers
- stay at least as large as today's smallest dial (220 dp, about a quarter of the screen's width)

**One place, one size.** The weight control stays where it is at every moment of the workout screen, so a moment can't change it. That is stricter than safety alone would need: a handle button can turn the weight on from any moment, and a control placed elsewhere in `rest` would jump just as the weight comes on.

## Widgets

**Levels**

- **Always:** on screen at every moment, never covered. Only the weight control, which has its own part in the file.
- **On screen:** must be on the screen itself at the moments listed. Optional at the others.
- **Reachable:** must be on screen or one tap away, in a [panel](#panels), at the moments listed. That is whenever the weight is off, and for `weight-steps` also while lifting, so you can always go lighter. A weight control style with − and + of its own covers `weight-steps`.
- **Optional:** use it or leave it out. Lifters can switch some of them off on top of a layout; the space closes up. Required widgets can't be switched off.

### Required

<!-- GENERATED:required -->
| Widget | Shows | Level | Areas | Smallest size (dp) |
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

**Warnings are not widgets**, and neither is the weight control. The app draws the warnings itself, on top, in every layout (safety cutout, motor not answering, start point moved, and so on). They never cover or move the weight control: they float over the rows above it. A screen with rows of its own therefore keeps those rows at least as tall as all the warnings together (340 dp), and can't have the rest timer, reps, log set or finish starting within that height.

### Optional

<!-- GENERATED:optional -->
| Widget | Shows | Versions | Areas | Smallest size (dp) |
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

Some widgets decide for themselves when they have something to show: music only while something plays, the coach only once it's set up, the program strip only in a program, the routine progress card only in a routine. A layout can't pick the `compact` version of `progress` yet; each lifter can, in Settings. A layout gives them a spot, not a rule.

### Not in the app yet

You can't use these in a file yet. *PR* means someone has built it. *Idea* means nobody has, as far as we know.

| Widget | Shows | Status |
|---|---|---|
| `arm-setup`, version `dots` | Arm dots along the `edges` at `setup` (#438) | PR |
| `arm-setup`, more versions | A wave (#448), a setup video (ei8htb8ll) | PR, Idea |
| `symmetry`, inside the weight control | Left/right balance as an arc (#455, #458) | PR |
| `speed`, as numbers | Three numbers (#458) | PR |
| `heart-rate`, small | Only the number | Idea |
| `music`, small | Cover and title | Idea |
| `progress`, more versions | A thin line (#455), also in #458 | PR |
| `set-graphs` | Range and speed through the set (#455) | PR |
| `session-history` | Sets logged so far in Free Lift (#458) | PR |
| `rep-power` | One bar per rep, like the stock app (kudy) | Being built |
| `muscle-map` | Muscles worked today | Idea |
| `compare` | This set next to last time's | Idea |

A file that names a widget this swonal doesn't have still loads: the widget is skipped, with a warning. For a version it doesn't have, see [What the checker says](#what-the-checker-says). `arm-setup` in `edges` is refused as not drawn yet.

### Panels

A `panel` is a button that opens other widgets, for example a "Modes" button above the weight control. Any Reachable or Optional widget can go in one.

```text
"lower": [[{ "panel": "Mode", "opens": ["modes"] }, { "panel": "Attachment", "opens": ["attachment"] }]]
"top":   ["lifter", { "panel": "Menu", "opens": ["menu"] }, "status"]
```

- A panel **never covers the weight control or a warning**. That way a panel can stay usable mid-set. Today you can change the weight and the mode while the weight is on.
- It's one tap, never two: no panel inside a panel.
- A button can go in any area except `edges`.
- `cable-bars` and the `audio` button can't go in a panel.

**What the app draws:**

- Panels in `upper`, `lower` and `bottom`, alone or as a column beside widgets and other panels.
- In `top`, one panel in place of the menu, between `lifter` and `status`. It can also open `finish` and `navigate`. The same top bar at every moment.
- The button shows the panel's name. A panel that opens `modes` or `attachment`, but not both, also shows what is picked: "Mode: Standard + Spotter".
- The panel opens above or below its button, clear of the weight control and the warnings. If a warning appears, it moves or closes. With too little room for all of it, it scrolls. With hardly any room, it doesn't open.
- One panel is open at a time. A tap outside it, the button again, Back or a dialog closes it. A tap on WEIGHT OFF turns the weight off and closes the panel, with that one tap.
- When a lifter hides everything a panel opens in Settings, its button is hidden too. The room stays, so nothing moves.
- Like the rows themselves, a panel above the dial can't hold `weight-steps`. One that starts where the warnings float can't hold the rest timer, reps, log set or finish.

**Not drawn yet:** panels in `left` and `right`, and any other top bar.

## The file

A calm screen with the demo behind everything and a low weight control:

```json
{
  "format": "swonal-layout",
  "schemaVersion": 1,
  "id": "big-demo",
  "name": "Big demo",
  "author": "kudy",
  "version": 1,
  "screens": {
    "workout": {
      "weightControl": { "style": "classic", "place": "low" },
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
        "setup": { "upper": ["exercise", "arm-setup"] },
        "ready": { "upper": ["exercise", "last-time"] },
        "lifting": { "upper": ["exercise", "reps"], "edges": "cable-bars", "right": [] },
        "set": { "upper": ["exercise", ["reps", "log-set"]], "back": { "show": "demo", "dim": 60 } },
        "rest": { "upper": ["rest", "up-next"], "back": { "show": "demo", "dim": 60 } }
      },
      "freeLift": {
        "areas": { "lower": ["weight-steps", ["navigate", "finish"], "records"] }
      }
    }
  }
}
```

Today's screen is a file too: [`standard.json`](../packages/android-kiosk/app/src/main/assets/layouts/standard.json). The app has a second one, [`flow.json`](../packages/android-kiosk/app/src/main/assets/layouts/flow.json): the routine progress card on top, the exercise beside the arm setup and attachment, the modes in one row and everything else under the dial. The demo takes the arm setup's place once the arms are right. **Settings > Workout Screen > Layout** switches between the two for the whole kiosk.

- A widget is its name, or an object when you want a certain version: `{ "widget": "up-next", "version": "compact" }`.
- **Lists:** in `upper`, `lower` and `bottom`, each entry is a row. `["reps", "log-set"]` is a row of two. `[["exercise", "last-time"], "demo"]` is a row of two columns, with two widgets under each other in the first.
- A moment replaces the areas it names and leaves the rest alone. An empty list (`[]`) clears an area.
- `freeLift` can have `areas` and `moments`. They're put into the layout first, so at a moment the moment still wins.
- `dim` goes from 0 (clear) to 100 (black).
- In this example the Modes panel is gone while lifting. That's allowed, because modes only have to be reachable with the weight off.
- Switching to another layout only happens while the weight is off. If you pick one mid-set, it waits.

### What the checker says

A file with a mistake is refused, with a reason you can act on:

> At `rest`, `modes` and `attachment` can't be reached. Your `rest` moment replaces the area `right`, which held the Modes panel. Put the panel in another area, or add it to `right` for that moment.

It lists every mistake it finds: first those in the names and the shape of the file, and once those are right, the rest. It checks that:

- names exist, and each widget can go in that area
- required widgets are there at their moments, and no widget is there twice
- rows fit side by side, and the rows with required widgets leave the weight control large enough
- the file is plain JSON without comments, at most 32 KiB

**So that a file made for a newer swonal still loads**, four things only get a warning:

- an unknown key at the top of the file is ignored
- an unknown key on a widget or panel is ignored too, and the widget or panel is shown. Showing too much is safer than hiding something.
- a widget this swonal doesn't have is skipped. A row that ends up empty goes too. A misspelled required widget is then reported as missing, and the warning names what you typed.
- a version this swonal doesn't have is drawn as one that fits the area. If the widget has none that does, the file is refused.

Any other unknown name or key refuses the file, so typing mistakes are found.

**About `when`**, these also only warn, and the widget is shown:

- a condition this swonal doesn't have. The warning names it, and what you may have meant.
- a condition that is more than a name, for example `{ "not": "arms-off" }` from a later swonal
- `when` on a widget you must have, on a panel or a widget in one, or in `top`, `left`, `right` or `edges`
- a widget with different rules in different places or moments

A `when` that is an empty list, a number, or true or false refuses the file.

**Planned:** when a later swonal adds a required widget, older layouts won't be refused. The app will put it in its usual place until the layout is updated.

## Looking ahead

- **Next:** themes, layouts, and widgets built in PRs. Each widget declares its name, level, versions, smallest size and areas, which is what a marketplace and a drag-and-drop editor need.
- **Later:** read-only widgets written in JSON. They would tie approved numbers (weight, reps, cable travel, speed, heart rate, rest left) to safe shapes (number, bar, arc, small graph, label) in theme colors, with no code.
- **Always separate:** outside services (Home Assistant, wearables, music, AI coaches) stay optional adapters that talk over standard APIs, outside the motor loop.

## Something you want is missing?

1. **Look for a version first.** If the widget exists but you want it drawn differently (a ring instead of a number), ask for or build a new version of it. That's much less work than a new widget.
2. **Not a coder, or no time?** Open an issue with a sketch, what it should show, and at which moments. If it needs a number swonal doesn't have yet, say so.
3. **Building it yourself?** Leave a note on the issue so nobody does it twice, then open a PR with:
   - an entry in the widget list ([`LayoutWidget.kt`](../packages/android-kiosk/app/src/main/java/com/swonal/kiosk/layout/LayoutWidget.kt)): name, level, versions, the smallest size it can still be read at, which areas it fits, and the views it draws
   - the view, for Android 6, with colors and fonts **only from the theme**
   - what it does when there's nothing to show
   - no direct motor commands: buttons use the same shared actions as the rest of the app
   - tests, and screenshots at each size in light and dark, with the weight on and off

   You don't have to try it in every layout, only at every size it says it supports.
4. **New required widgets, weight control styles and areas** affect everyone's layouts. Please discuss those first.

The widget and style tables above are generated from the code, and a test fails if they don't match. To update them, run this in `packages/android-kiosk`:

`UPDATE_LAYOUT_DOCS=1 ./gradlew :app:testDebugUnitTest --tests '*LayoutGuideTest'`

## What a layout can't do

- Remove, cover or hide WEIGHT OFF or a safety warning
- Send anything to the motor, or change how weight, reps or logging work
- Contain code, web links or its own fonts
- Change pages the app doesn't read from a layout yet (everything but the workout screen). Themes color those, but they stay normal app code for now.

## How the shared designs would fit

This is our reading of them, on paper. Corrections are welcome, especially from the people who made them.

| Design | Weight control | What changes by moment | Also needs |
|---|---|---|---|
| Today's screen | `classic`, middle | Rest timer takes the place of balance and speed | Nothing: it's the first layout |
| #455 | `tap`, middle | Demo, then reps, then log set, then rest, all above it | `set-graphs`; its home, "Who's lifting?" and taking turns stay app code |
| #458 | `classic` with `symmetry` inside, middle | Rest gets its own screen | Its controls panel moved so it doesn't cover the weight control; its pages stay app code |
| taylor.3214's mockups | `buttons` or `numeric`, low | Arm guide, then cable bars; modes open beside the weight control | Full-screen demo, `rep-power`, `muscle-map`, and a `log-set` button, which we don't see in the mockups |
| Dashboard Studio | Its own, low | Arm guide only at `setup` | Its 9 slots map to `upper`, `left`, `right` and `lower`; its tray becomes panels |

## Open questions

1. Is anything missing that your design needs?
2. Are the required levels right? Today the weight buttons, mode buttons and cable bars can't be hidden or moved at all. This would loosen that.
3. Modes can be changed mid-set today. Should a layout have to keep them reachable while lifting?
4. Can the Tonal's tablet play a full-screen demo smoothly while showing live numbers? This has to be tried on a real one.
5. Should layouts also cover the web kiosk, or only the Tonal's own screen to begin with?
6. Where should shared layouts live? A folder in the repo is the simplest start, checked automatically on every PR.
