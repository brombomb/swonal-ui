# Workout History — Design (Android kiosk)

Status: agreed design, not yet implemented. Kiosk only; the web app gets the same screens later.
This project also lays the data groundwork for a future achievements system (not built here).

## 1. Data groundwork

- **Every set records its lifter.** New `user_id` on `set_logs`. Today a set belongs to whoever
  started the workout, so in partner ("work-in") mode a partner's sets land in the starter's
  history. Existing sets are back-filled from their workout's lifter; old partner data is not repaired.
- **PR log.** New table: one row per PR — lifter, exercise, workout, set, weight, reps, mode,
  previous record, date. Written in the same transaction as the set.
- **The PR log is derived, not synced.** It can always be rebuilt from the sets, so each device
  builds its own: a one-time replay of every old set on upgrade, a rebuild of the affected
  lifter + exercise after a sync pull or restore brings in sets, and after an edit/delete.
  The web app rebuilds its own when its screens are built.
- **Deletion marks.** `deleted_at_ms` on sets and workouts, added with the history data layer so
  every new query excludes deleted rows from the start.
- **Local time.** Timestamps stay stored in UTC; every display and every day/week/month grouping
  uses the kiosk's time zone. A workout that crosses midnight counts on the day it started.
- **Week start per profile.** New profile setting, default from the device region (Sunday in the
  US). Weeks/months/years are always computed when viewed, never stored, so changing it is instant.
- **Workout duration.** Start → finish. If the workout was never finished, or finished more than
  30 minutes after its last set, the last set's time is the end and the duration is marked approximate.
  Workouts with no sets are hidden.
- **All-time means all-time.** History is queried by date range with each workout's sets, reps and
  volume summed in SQL (one grouped query); period totals add those up in Kotlin, because time needs
  each workout's duration rule — no more "last 25/50 sessions" caps. Indexes on sets by (lifter, time) and (lifter, exercise, time).
- **Lighter reps count in rep totals, not records.** Reps an assist made lighter (`assisted_reps`, as many
  as the 500-rep cap leaves after the full reps) count in every rep total (History, Calendar, Lifetime,
  Summary, Exercise History, awards, the post-workout summary, the shared workout). A set with only
  lighter reps still counts in volume, the chart's volume and set count, and muscle readiness (a workout
  with no full-weight rep of the exercise has no chart point). Best sets, PRs, records, the chart's best,
  estimate and most reps, and Last Time use full-weight reps only.
- **Server copy.** server-app stores the same synced data (set lifter, week start, edits and
  deletion marks) so sync keeps working. No web screens yet. Today sync treats sets as
  append-only on both sides, so edits/deletes need sync changes (PR 14b).
- **Platform constraint.** Kiosk is minSdk 23: no `java.time`, no chart/animation libraries — use
  `Calendar`/`SimpleDateFormat` and hand-drawn views/built-in animators.

## 2. PR rules

- **A PR is a new best set:** heavier than ever, or the same top weight for more reps.
- **One record per exercise, from any mode** (Spotter included), using the base weight you set.
  Extra load a mode adds is ignored. Works automatically for any new mode (e.g. the experimental
  modes in brombomb/swonal-ui#128); unknown modes display their raw name.
- **Mode is stored on every PR.** History shows a small mode tag on non-Standard sets; the in-workout
  celebration doesn't show the mode.
- **First time doing an exercise** is recorded as a "first", not counted as a PR.
- **Bodyweight exercises:** the record is the most reps in one set.
- The existing single-best record used by the progressive-overload hint and the partner starting
  weight keeps working as today.

## 3. Best set

Heaviest weight, more reps breaks a tie (bodyweight: most reps). Used in workout cards,
comparisons, and the exercise chart.

## 4. History screen

- Replaces today's History screen.
- Lifter pills at the top choose whose history you see; they apply to every tab.
- Tabs: **Summary · Calendar · Exercises · PRs · Strength · Lifetime · Awards**.
- Partner workouts show only the selected lifter's sets, labelled "Partner workout with …".

## 5. Calendar

- Month grid, week starting on the profile's day, today highlighted, future days greyed.
- Previous/next month arrows and a **Today** button.
- Workout days shaded in 4 levels by that day's volume compared with the lifter's own last 90 days
  (one shade when there's too little history), in History's load colors: mint, yellow, orange,
  pink-red, the same scale as the Summary body map.
- A **Week** column ends each row: the week's workout count over its volume ("3" over "12.4k lb"),
  "—" for a past or current week with none, blank for a week that hasn't started. A week that
  crosses a month edge counts all 7 days. Display only.
- Tap a day: one workout opens it; several show a short list first.

## 6. Week and month summaries

- Week/Month toggle, arrows to step back.
- Shows: workouts, total time, volume, sets, PRs, sets per muscle group.
- Each number shows the change vs the previous period ("Volume +12%"). An unfinished period is
  compared with the same point in the previous one; "—" when the previous period had nothing.
- **Weekly streak:** weeks in a row with at least one workout. The current week doesn't break it
  until it's over. Shows current and longest.
- Muscle groups: Chest, Back, Shoulders, Arms, Core, Legs (squat), Legs (hinge), Other (any custom
  group). "Legs (squat)"/"Legs (hinge)" are display labels for the catalog's "Legs" and
  "Legs / Posterior".
- **Muscle Recovery & Readiness** opens by default in the Tonal's **History → Summary**.
  It is the Companion dashboard reproduced as a native Kotlin view (no embedded browser engine,
  so the APK stays small): four stat cards, the front/back muscle map shaded by 72-hour load
  (tap a muscle or use the picker), a ranked muscle table with load pills, and a training
  recommendation. It reads on-device workout data for the selected lifter, refreshes every
  minute, and works fully offline.
  Use **Period totals** for the date filters, period body map and set-count bars.
- **Body map** (above the muscle-group bars): front and back figures with each muscle shaded in 4
  levels by its weighted sets in the period, relative to the period's most-worked muscle, with a
  "Lighter → More" legend. The levels go mint, yellow, orange, pink-red (the web muscle map's
  low/mid/high load colors, with orange between, shared with the Calendar), deeper on the light
  theme; they don't follow the lifter's accent. Untrained muscles stay gray. It counts the same sets
  as the bars. A catalog exercise counts each primary muscle of its muscle profile as 1 set and each
  secondary one as 0.5. An exercise without a profile counts its own muscle tags (the first as
  primary); broad tags such as "Chest" aren't drawn. The figures and muscle names are the web History
  page's muscle map. Display-only (the regions are too small to tap); the bars keep the numbers.

## 7. Workout detail

- Header: routine name or "Free Lift", date and start time, duration, volume, sets, PR count.
- One card per exercise in the order done; each set as weight × reps with a mode tag if not Standard.
  A set with lighter reps (reps an assist such as Burnout made lighter) adds a second line, "+ 12 Burnout".
- Best set highlighted; PR sets badged.
- Comparison "Last: 60×10 → Today: 65×10 ▲": a routine vs the last time you did that routine;
  a Free Lift vs the last time you did each exercise.
- Tap an exercise to open its history. Edit/delete controls (section 13).

## 8. Exercise history

- Ways in: from a workout, from a PR, or the **Exercises** tab (everything you've done, most recent
  first, filterable by muscle group).
- Header: PR, "Best in Eccentric: 105 lb · Best in Chains: 105 lb" for each non-Standard mode used
  (information only — not PRs), times done, first date.
- Chart: best set's weight per workout (optional estimated one-rep max and volume views); 3 months /
  1 year / All; PRs marked. Bodyweight exercises chart reps only.
  The estimate is the workout's highest Epley estimate of any set; bodyweight charts the most reps in
  one set. Volume is the sum of the stored volume of the workout's live sets of the exercise with at
  least one rep, any mode; its caption reads "Nov 28, 2026 · 3,450 lb · 4 sets" in the lifter's unit.
  It opens on the shortest range that has a workout; tap the chart to read a workout's value.
- Workout list below, newest first, 20 at a time; tap to open the workout.
- Deleted or merged exercises still show, under their current name.

## 9. PR timeline

- Newest first, grouped by month: "Mar 3 — Deadlift — 185 lb (+10)".
- Filter by exercise; tap to open the workout. "First time" entries hidden unless switched on.

## 10. "Last time" during a workout

- Under the current exercise: "Last time (Nov 28): 60×10, 65×8, 65×8 · PR 70 lb".
- Follows whoever's turn it is in partner mode; refreshes after each set; never slows lifting.

## 11. Lifetime and year in review

- Lifetime: total workouts, volume, sets, reps, time; longest weekly streak; first workout date;
  most-done exercise.
- Year in review (year picker): the same totals for that year, PR count, best month, most improved
  exercise (biggest gain in best weight among exercises done 3+ times that year).

## 12. Ready for achievements

All of these can be computed from the data above: total weight lifted, day and weekly streaks,
several PRs in one workout, PRs in a given mode, first time doing an exercise, milestone counts.
No achievements are built in this project.

## 13. Editing and deleting

- From workout detail: edit a set's weight or reps, delete a set, delete a whole workout. Editing reps
  changes the full-weight reps; a set's lighter reps stay as logged, and raising reps can't take full plus lighter reps past 500.
- Confirm first, then a few-second **Undo**.
- After any change, totals update and that exercise's PR log is recalculated (deleting a PR set
  restores the earlier record).
- Deletions are marked, not erased, so sync tells the server and nothing comes back.
- The workout in progress can't be edited or deleted from History.
- Anyone using the unlocked kiosk can edit any profile's history (there are no per-profile PINs;
  the only lock is the kiosk-wide passcode).

## 14. PR celebration

- ~3-second overlay: trophy pops in, confetti in the profile's accent color, message like
  "New PR! Bench Press · 110 lb × 8 · +10 lb". Partner mode names the lifter.
- Plays after the set is logged and never blocks the rest timer or the next set; a tap or a lift hides it
  and stops its sound, and none starts mid-rep. Kiosk sound: a PR fanfare (the web keeps its chime) with
  the music dip; an award adds a twinkle or ding after the set's own sound.
- Uses the new PR rule; a "first" gets a small "First time!" note instead. Each PR in a workout
  celebrates; the post-workout summary lists them all.
- Built with built-in Android animation (API 23 safe, light on Tonal V1 hardware).

## 15. Strength Score

A just-for-fun score in the style of Tonal's, computed on the kiosk from logged sets. It is a report
only: it never changes a weight, an attachment or the motor, and nothing is stored or synced. The rules
live in `com.swonal.kiosk.strength` (`StrengthMoves`, `StrengthEngine`).

- **Move → group → region → overall.** A move's points are 500 × its estimated 1RM ÷ its movement
  type's baseline (500 ≈ a typical intermediate lifter on Tonal; no cap). A muscle group is the
  weighted average of its moves: each weighs its workouts (at most 10), doubled for compound moves.
  A region (Upper body, Lower body, Core) is the plain average of its trained groups, and the overall
  is the plain average of the trained regions. Untrained groups and regions are left out, not counted
  as 0, so one core set gives a core score. Apart from the 1RM estimate's 0.1 lb rounding, only the
  shown numbers are rounded (half up).
- **Estimated 1RM.** Epley, as on the PRs tab, at the logged (dial) weight, so modes add nothing. Reps
  above 12 count as 12. Alternating moves log both sides' reps, so their reps are halved (rounded up).
  One-handle moves (dial number at face value) and single-leg hinges have about half the two-handle,
  two-leg baseline.
- **Can it go down?** A move uses its best estimate over its last 3 workouts with a counted set of it.
  A new best counts at once; it drops only after 3 lighter workouts of that move in a row; time off
  never lowers it.
- **Region map.** By the move's main muscle group: Chest, Back, Shoulders, Arms → Upper body (82 library
  moves); Legs and Legs / Posterior → Lower body (47); Core → Core (16). Each library move also has a
  movement type (press, row, curl, squat, hinge, chop…) that sets its baseline and compound flag; a test
  pins every catalog key to one. A custom exercise counts when its muscle group is one of the seven
  standard ones (any case), with a generic type for that group; a library move edited into another
  region's group scores as that group's generic type.
- **Which sets count.** `strengthReportFor` (`db/history/StrengthQueries.kt`) reads the lifter's live sets:
  a set belongs to its own lifter, or to the workout's owner when it names none. Deleted sets and deleted
  workouts never count, nor do workouts whose start can't be read or is before 1970. A set needs at least one
  completed rep and a weight from 0 to 200 lb (heavier rows are bad data).
- **What doesn't count:** bodyweight moves (Push-Up), off-Tonal moves, time-tracked moves, exercises
  whose group is "Full Body" or other text, sets whose exercise row is missing (an exercise deleted from
  the library keeps counting), and sets at 0 lb. Each move that doesn't count is still listed in the
  report with its reason and never changes a number. A move with only 0 lb sets is listed as no weight
  (`NO_WEIGHT`); a move with any heavier set scores normally and just skips its 0 lb sets.

### Profile pill

The active lifter's pill on the main screen shows a dumbbell and their overall score between the name and
the weekly streak flame ("Sam [dumbbell] 512 [flame] 3"; `ui/StrengthBadge.kt`). It is read again after any
change to logged sets (a new set, a History edit or delete, a sync) or to an exercise, and hidden when the
lifter has no score or the read fails.

### Strength tab

- History's Strength tab (between PRs and Lifetime; the tab labels stay on one line) shows the
  selected lifter's Strength Score: the big overall number, "Average of the parts you train", and the
  change since the previous workout that had a scored set ("▲ 8 since Mar 3" / "▼ 3 since …"; nothing
  when it is unchanged or the first score). Below it, Upper body, Lower body and Core, each with its
  muscle groups; a part the lifter hasn't trained reads "Not counted yet".
- Between the score and the parts, "Over time" charts the score with one dot per day (the exercise chart's
  view, with a quieter selection: a faint dashed line and a ring around the dot). Overall or one trained
  part: a day's dot is the score after that day's last workout that trained the line (any scored set for
  Overall, a set of one of the part's groups for a part), so a part gets no dot on a day that didn't train
  it. Timeframes: 1 month, 3 months, 6 months, 12 months and Lifetime, each counted back from today's
  date; a timeframe is offered only when the history reaches back past its start (a longer one would draw
  the same line as Lifetime), and the row is hidden when Lifetime is the only one. It opens on 3 months;
  when that has fewer than two days, on the shortest longer timeframe that has two; else on Lifetime (so a
  lifter with less than 3 months of history opens on Lifetime). The axis starts at the first day shown, not
  at the timeframe's start, so the line always spans the width, and ends today (or on the latest day, if the
  clock has moved back before it). A ringed dot beat every
  earlier day of that line, over all history; tapping one shows "Mar 3, 2026 · 512", plus "New high" when
  it is ringed, how many of the day's workouts trained the line when more than one did, and the groups first
  counted that day
  ("Back counted for the first time"), since a newly counted weaker group lowers the average. The chips
  only change the view, and start over when the tab rebuilds its body: a tab or lifter switch, or a reload
  that changes what the tab shows (the report, the weight unit or the score card). A reload that changes
  none of these keeps them. Hidden until the lifter has scored workouts on two different days; a timeframe
  or part with fewer than two days says so instead of drawing.
- With no scored set yet it says "No Strength Score yet" and "Do any workout to get your first Strength
  Score." A failed read shows an error with Try again, never zeros.
- It reads `strengthReportFor` off the main thread and reloads while shown when a set is logged, edited or
  undone, when the lifter's weight unit changes, or when an exercise is edited (a changed group,
  accessory, place, sides or tracking can change what counts). Like the rest of History it stays viewable
  while the kiosk is locked; it has no controls that change data or weights.
- Below the score (and the region cards, when there is a score), "What counts toward your Strength
  Score" lists the lifter's scored moves by region in the score's own order, each with its points, its
  estimated 1RM in the lifter's unit and its workouts with a weighted set. "Not scored" lists every other
  move the lifter did with its reason (bodyweight move, done off the Tonal, timed move, custom move
  without a standard muscle group, no weighted sets yet, or exercise no longer in the library, when its
  exercise row is missing). "How it works" sums up the rules in a few lines and shows even before the
  first score. Read-only (`StrengthMovesSection`, text in `StrengthMovesModel`).

### Post-workout summary

- A "STRENGTH SCORE" tile beside the heart-rate tile (or alone across the row when there is none),
  after the new PRs (`ui/dialogs/StrengthSummaryLine.kt`): the workout owner's score right after this
  workout ("512"), a chip with its change since their previous scored workout ("▲ 8", "▼ 3", "No change",
  or "First score" for their first), and, from their second scored workout, a trend line of their last
  7 scored workouts up to this one. The change is the difference of the two shown (rounded) overall
  scores.
- Owner only: a work-in partner's score is not shown here.
- The summary never waits for it. The score is read when the summary opens, with the awards card's time
  limit; it shares the database with the awards read, so the limit includes any wait for it. The tile
  stays hidden when the read fails or runs out of time, or when the workout had no scored set.
- Each PR card says the record that set beat, from the PR log ("was 150 × 6 · est. 1RM 185.8"; a
  bodyweight record is its reps, "was 12 reps"), even when that record was set earlier in the same
  workout. When two different weights would read the same in kg, that card shows both to 0.1 kg.
- A chip under the total weight compares it with the last time the owner did this routine ("▲ 6% vs
  last time", "▼ 3% vs last time", "Same as last time"; a rise past 999% reads "▲ 999%+"), rounded
  as History rounds a change. "Last time" is the most recent earlier finished workout of the routine
  with volume of the owner's own in it, a work-in partner's workout included; both sides count only
  the owner's own sets. Unlike Workout Detail, an unfinished workout never counts. No chip for a Free
  Lift, with no earlier such workout or no volume this time, or when the read fails or takes longer
  than the awards card's limit (`db/history/PreviousSessionQueries.kt`, `ui/dialogs/summary/VsLastTime.kt`).

## PR plan

Rules: each tab/screen in its own file under `ui/history/`, each feature's queries in its own
file under `db/history/`; schema changes only in groundwork PRs; the new screen sits behind an
admin "Try new History" switch until PR 16. Target ≈300–500 production lines per PR.
Estimates are production lines / test lines.

| # | PR | Needs | Est. |
|---|---|---|---|
| 1 | Record the lifter on each set (+ this doc) | — | 170 / 200 |
| 2 | Week start setting + local-time helpers | — | 230 / 150 |
| 3 | History screen shell, switch, navigation hooks | — | 250 / 30 |
| 4 | PR log, new PR rule, rebuild | 1 | 360 / 280 |
| 5 | History data layer (+ deletion columns, weekly streak) | 1, 2 | 280 / 200 |
| 6 | "Last time" during a workout | 1 | 130 / 80 |
| 7 | Calendar tab | 3, 5 | 300 / 80 |
| 8 | Summary tab | 3, 4, 5 | 450 / 200 |
| 9 | Workout detail | 3, 4, 5 | 380 / 150 |
| 10a | Exercises tab + exercise page | 3, 4, 5 | 350 / 120 |
| 10b | Exercise progress chart | 10a | 250 / 80 |
| 11 | PR timeline tab | 3, 4 | 220 / 60 |
| 12 | Lifetime + year in review | 3, 4, 5 | 380 / 150 |
| 13 | PR celebration | 4 | 300 / 60 |
| 14a | Edit/delete — kiosk data | 4, 5 | 420 / 280 |
| 14b | Edit/delete — sync + server | 14a | 400 / 250 |
| 15 | Edit/delete buttons | 9, 14a, 14b | 250 / 80 |
| 16 | Switch over, remove old screen | all | +30 / −550 |

PR 15 must not merge before 14b, even though the screen stays behind the "Try new History" switch
until PR 16: an edit or deletion made on a kiosk without 14b's sync of edits and deletion marks
would never reach the server or other devices.

### Implementation rules (from the feasibility review)

- **Version skew is safe if new fields are optional.** The kiosk JSON parser ignores unknown keys
  and the server's zod schemas strip them, so old/new kiosk and server keep syncing. Every new
  synced field is nullable, and a missing value on pull keeps the local value
  (`COALESCE(excluded.x, local.x)`), never a default — users and sets merge whole rows, so a
  default would reset a week start or erase a set's lifter.
  Example, a new kiosk syncing through an old server that drops `userId`: the server stores the
  set with no lifter. Another device that pulls it stores the session owner, marked as inferred
  (`set_logs.user_id_inferred = 1`; reads also fall back with `COALESCE(sl.user_id, ws.user_id)`).
  This is the same fallback as old partner sets, which the upgrade back-fill also marks inferred.
  An inferred lifter is replaced by the next pulled lifter, and push/export send it as NULL so a
  fallback never travels as a recorded lifter. The pushing kiosk keeps its own lifter, because
  pull never replaces a recorded one. Known limit: once the server is upgraded it doesn't learn
  those lifters, because a kiosk pushes only changed sets, so upgrade the server before the kiosks.
- **The server trusts a pushed set's lifter**, like every other pushed field: the sync API has one
  trust level (an authorized kiosk on the home network), and the server keeps no partner list for a
  synced session to check against. The server stores a lifter when a set is created and fills in
  one it never stored on a later push, but never replaces a stored lifter; a kiosk never replaces a recorded (non-inferred) one.
  It does check that the lifter is a profile it has (soft-deleted ones count): an unknown one is
  stored as none, so reads fall back to the session owner and a later push can still fill it. A
  kiosk therefore sends the unchanged profile of every set lifter it pushes in `lifterProfiles`,
  which the server only uses to create a missing profile, never to merge over one it has. The
  created profile keeps the snapshot's version, and a pull adds the profile of every lifter its sets
  name. A kiosk stores a pulled or restored lifter only if it has that profile; otherwise the set is
  the inferred owner's.
  The REST set route (`POST /sessions/:id/sets`, on both engines) refuses an explicit `userId`
  that isn't a live profile, the session owner included.
  Without a `userId`, both engines use the active lifter only for the active session, otherwise
  the session owner. On the server, an empty active user, or one who is active only because they
  queued their next workout (not chosen since, and not a work-in partner), also falls back to the
  owner. An empty
  pulled or restored lifter counts as none.
- **Server columns** are nullable so `prisma db push` (run by Docker on start) adds them without
  data loss. If brombomb/swonal-ui#103 lands first, use its startup column helper too.
  Outside Docker (no `db push`), the startup helper adds them (another process adding the column
  first counts as done); if adding `SetLog.userId` fails, startup stops (HTTP server and MCP stdio entry alike, via `runStartupSchemaUpgrades`) rather than
  serving set reads and writes that would fail.
- **Rolling the server back past PR 1 is not supported without data loss.** The older image's start
  command (`prisma db push --skip-generate`) sees the new columns (`SetLog.userId`, and any column a
  later History PR adds, such as the week start from PR 2 and PR 14b's `deletedAtMs`/`revisionMs` on
  sets and workouts) as columns to drop. Prisma's data-loss
  guard refuses, so the container won't start.
  - Back up right before upgrading (`GET /api/admin/backup/db`). Rolling back means stopping the
    server and restoring that backup, which loses anything written to the server after the backup
    was taken. Kiosks keep their own copy, but they won't re-send workouts they already synced, so
    those stay missing on the server.
  - Forcing `--accept-data-loss` instead drops the stored lifters (and week starts, edits' revisions
    and deletion marks: deleted sets and workouts show again on the server until kiosks re-send them).
- **Known limit: two different recorded lifters for one set never converge.** The server keeps the
  first lifter it stores (a later push with another one is accepted but doesn't change it), and a
  kiosk keeps a lifter it recorded. This needs two devices to record a lifter for the same set id
  and session, which only happens if something upstream is already wrong (a set is recorded by the
  device that logs it; every other device receives it, inferred until a real lifter arrives). So
  there is no conflict resolution; PR 14b's update-if-newer sync is where one would go.
  - The same applies to the server filling a lifter on a stored set that has none (a legacy set,
    or one that came through an old server). Any push for that set in the same session can fill
    it, and the first fill is final. The server records no origin device per set, so it can't
    limit the fill to the set's own kiosk. In practice the recording kiosk is the one sending it:
    a kiosk pushes only sets it changed, and sends an inferred lifter as NULL, which never fills.
  - The REST set route checks that an explicit `userId` is a live profile, not that the lifter
    belongs to the session. The server has no session-participant list (partner mode is coordinator
    state, not stored per session), and any authorized caller can already write any set. A
    wrongly attributed set stays as stored, like any other wrong set field.
  - Likewise, an authenticated WebSocket client can set the active user or partners without a
    participation check, and that decides the fallback lifter for sets logged without a `userId`.
    Admitted clients are trusted at one level, and there is no participant model to check against.
- **New kiosk columns** use the existing `ensureColumnUnlocked`; back-fills are idempotent
  (`WHERE … IS NULL`). The PR-log rebuild is guarded by a version flag in `app_settings`.
- **History never reads `workout_sessions.total_volume` or `personal_records`.** Both are merged
  with MAX in sync (they can never go down), so they can't reflect edits/deletes or a single
  partner's share. History sums the lifter's sets and uses the PR log instead.
- **Things that move set or exercise ids must update derived data:** exercise merges
  (`remapExerciseIdUnlocked`), sync pulls and backup restores trigger a PR-log rebuild of the
  affected lifter + exercise (all of it after a restore).
- **Edit/delete (14a/14b):** 14a switches the kiosk's other readers (overload hint, partner start
  weight, main-screen PR badge, AI coach, post-workout summary) to derived values so a deleted
  set stops counting locally. 14b makes sync carry edits and deletion marks for sets and workouts
  (update-if-newer instead of insert-or-ignore), recomputes workout volume from non-deleted sets
  on both sides, and filters deleted rows from server reads (REST, exports, MCP, AI coach).
  Known limit: a workout already shared to friends (Nostr) isn't un-shared.
  How 14b does it:
  - Sets and workouts sync two new optional fields, `deletedAtMs` and `revisionMs` (the row's
    `updated_at_ms` on the kiosk; stored as `SetLog`/`WorkoutSession.revisionMs` on the server).
    A row with `revisionMs` comes from an edit-aware peer: its `deletedAtMs` is authoritative
    (null = live; omitted = keep the stored mark) and it replaces a set's weight, reps, volume and
    mark, or a workout's mark, only when its revision is newer. A row without it (an older kiosk or server) stays append-only, so a
    missing field never reverts an edit or clears a mark. A server row synced before 14b has no
    revision; its set or start time stands in, so any later edit wins.
  - The workout in progress is never changed by a pull: the kiosk keeps its row, re-stamps it newer
    and pushes it back. A workout being finished (no longer active, not yet completed) counts as in
    progress too, for pulls and for History's own edits and deletes (they answer "in progress").
  - When a pushed deletion hits the workout the Home Server advertises as active (another client's),
    the server sends WEIGHT OFF to the daemon first, then ends that workout (no completion event).
    REST completion of such a deleted workout does the same before answering 404. A set request
    that finishes after that doesn't start a rest timer for the ended workout.
  - Known limit: that WEIGHT OFF carries no workout identity (the daemon's commands have none) and
    isn't confirmed (no daemon ack, as for every other server-side disable). It is sent only while
    the deleted workout is still the active one, but if a new workout takes the motor in the
    milliseconds before it lands, the new workout's weight turns off too. The daemon's heartbeat
    watchdog, disconnect and inactivity cutoffs stay the backstop for a lost command.
  - The stored `PersonalRecord` still only goes up (sync keeps the higher of two), so the server's
    weight targets don't read it. Partner rotation starts from 85% of the next lifter's heaviest
    live set with a rep (`workingMaxWeightLb`, the kiosk's derived-record rule). The overload hint
    starts from the lifter's latest live set, whatever its reps, and uses 85% of
    `workingMaxWeightLb` only when there is none. The stored record is used only where the lifter
    has no counted set (one with a rep) of the exercise, deleted or not, on the server and the
    kiosk, so a 0-rep set logged as such doesn't hide a seeded record.
  - A stored record whose counted sets are all deleted is removed, so it stops showing and
    travelling: on the kiosk after a History change or a pull (for the pairs whose sets it changed
    and every pulled record), on the server after a push (for the pairs in its workouts and every
    pushed record), each after its record merge, so a device that still holds the old record can't
    bring it back. A record with live sets is raised to them, created if missing, and never lowered
    (the MAX merge would raise it again from any peer); readers use live sets instead. So a workout
    that comes back (a History Undo, a workout in progress that refused a pulled deletion, one made
    active again) gets its record back: the kiosk raises its own and marks it for sync, and the
    server rebuilds its own from the pushed workout. A seeded record the lifter has since logged and
    then deleted every counted set of goes too (readers already ignored it once a counted set
    existed).
  - Only a set stored with its lifter changes a stored record (removes, raises or creates it). A set
    whose lifter is inferred from the workout's owner (the kiosk's `user_id_inferred`: back-filled,
    or pulled without one; a server `SetLog` with no `userId`) may be a partner's that a later sync
    names, so a record raised from it could carry someone else's lift and one removed for it could be
    a seeded record nothing can rebuild. Such a record stays stored, as before this change; readers
    still count the set for the owner, so they show the same records either way.
  - Known limit: an older kiosk or server keeps such a record (readers on an updated device ignore
    it). An older kiosk sends it again only if it logs a new record on that exercise, and an updated
    receiver then keeps it only while that exercise has a live set.
  - Known limit: a set edited down to 0 reps stops counting, so if it was the lifter's only counted
    set of the exercise, the stored (only-up) record serves as the working weight again. Nothing
    makes such an edit: the kiosk's History refuses reps outside 1–500 and the server has no editor,
    so only a hand-made push can. The target stays within 5–200 lb.
  - Revisions and deletion marks saturate at the end of year 9999 (no real clock gets there); at
    that ceiling an equal revision wins, so a kiosk's +1 repair of a saturated row still applies.
  - The push response says `historyEditSync: true`. The first time a server says so, the kiosk
    re-sends every deleted row and every set whose revision is later than the time it was logged (any
    edit, however soon), which an older server would have dropped. The server applies each only if
    it is newer than what it holds.
  - A workout made active again (a failed routine switch's recovery) is brought back if a pull or a
    History change marked it meanwhile, under the database lock, so the workout in progress is never
    deleted. Session writes never move a workout's revision back, even with the kiosk clock behind.
  - Known limit: an Undo acknowledged by an older server (after the server was rolled back from 14b)
    isn't re-sent when it is upgraded again; only rows still marked deleted are. A kiosk that still
    holds the old mark can then delete the workout again.
  - Known limit: the newest change wins. A set edited on one kiosk after another kiosk deleted its
    workout, before the two sync, brings the workout back with just that set: the edit also
    updates the workout. Deleting it again settles it on every device.
  - Sync trusts every authorized kiosk (one trust level, as for set lifters): a sync client can edit
    or delete any profile's history on that server, the same scope as History on an unlocked kiosk.
    With an app passcode set, `/api/sync` requires it like every other `/api` route; with none set,
    the Home Server trusts its LAN, as it already does for every other write (profiles, routines,
    workouts).
  - Server reads (REST sessions and overload, CSV/JSON exports, MCP including `get_workout_history`,
    AI coach, a routine's last finish) skip deleted sets and workouts; REST refuses to add a set to or
    complete a deleted workout. The records they show (`/api/prs` for the web's PR cards and weight
    preset, the MCP profile resource and strength history, the AI coach) come from live sets like the
    kiosk's (`liveRecords`): the stored record only where the lifter has no counted set of the
    exercise, deleted or not. `get_workout_history` still counts a stored record older than a workout
    as "before" (seeded records), unless the lifter deleted a counted set of that exercise or edited
    one (even to 0 reps). It lists a workout only if the lifter has a live set in it.
    A set logged over REST is a "new PR" against the live record before it, not the stored one. An
    open web page shows these once it reloads its data (sync doesn't push a refresh to it).
  - Deleting an exercise (REST and kiosk) counts only live sets: one whose sets were all deleted can
    be deleted. It is only marked, like every exercise delete, so its deleted sets keep pointing at a
    stored row and sync still carries their marks. An Undo or a newer edit from another device can
    bring such a set back; it then points at a deleted exercise, the same state as a set logged
    offline on an exercise another device deleted, which History already shows (deleted exercises'
    sets stay history). Sync pull and the restore
    bundle still return deleted rows, with their marks, so every device learns of a deletion.
- **Edits vs the workout in progress (15).** An edit reads the workouts in progress inside its
  transaction and holds them still until the write is done: the engine changes its active workout
  only under the same guard (`ActiveWorkoutGuard`). A workout start holds the workout it may put
  back if the start doesn't apply; putting it back is one guarded step that brings it back if a pull
  deleted it meanwhile. A start switches the lifter only together with
  activating its workout, so a refused start changes nothing (with one explicit fallback in
  `startWorkoutFromBlocks`: if `prepareSession` fails while the motor operation still succeeds, the
  requested lifter may appear in the UI without activating a new session, and any queued request
  stays queued until it has a durable session). Edit dialogs close themselves and History when weight engages.
- **Testing.** Data PRs are covered by JVM unit tests (the kiosk DB runs on JVM SQLite). UI PRs
  have no automated UI tests in this repo, so each needs a check on a real kiosk.
- **Follow `AGENTS.md`.** In particular the WEIGHT OFF rule: every History screen and dialog
  auto-closes when weight engages (the shell does this; a dialog opened from History must unwind
  History too), and the PR celebration (PR 13) must never cover or block the WEIGHT OFF dial —
  it plays while weight may still be on. Changes to `@Serializable` models need
  `:app:assembleRelease` checked (R8/proguard).
- **One period type.** Use `history.HistoryCalendar.PeriodKind` everywhere; the shell's own
  `ui.history.PeriodKind` (added in parallel) is replaced by it in the first PR that touches both.
- **Lessons from Wave 1 (Windows dev box):** Gradle needs JDK 17 (`~/.jdks`) and `ANDROID_HOME`;
  server tests need a pre-seeded `DATABASE_URL` because the test setup can't spawn `prisma` on
  Windows. These kiosk tests fail locally on Windows and also on `history-base` (sockets/shell):
  `StockHandoffTimeoutTest`, `SwonalProtocolTest`, `MotorStateCheckTest`, `BoundedShellTest`.
  Server startup column helpers live in `services/schemaUpgrade.ts` (PR 1 and 2 each add one).
- **Overlapping open PRs.** brombomb/swonal-ui#103 adds plan columns to sets and touches the same
  sync code as PRs 1 and 14b. The open kiosk stack (#73 → #74 → #75 → #130) changes
  `LocalWorkoutEngine`, `SwonalDatabase*`, `SwonalRepository` and `MainActivity`. History PRs keep
  edits to those files to small hooks and put new code in new files. Specific effects:
  - #73 adds `workout_sessions.prepared` (a workout created before it applies): history queries
    must skip `prepared = 1` once it lands. It rewrites partner rotation in `logSet` (the partner
    start weight moves into a `partnerTargetLb` helper, a 14a change site) and heavily rewrites the
    set-logging flow in `SwonalRepository` where the PR banner lives (PR 13) and exercise changes
    happen (PR 6).
  - #74 adds per-lifter remembered exercise settings (`exercise_settings`, local only). PR 6's
    "last time" line sits next to it and complements it (it shows past sets; #74 loads the weight).
  - #75's Auto weights read `personal_records` for a first-time weight: one more reader for 14a.
  - #130 is web-only: no effect.
  - So PRs 6, 13 and 14a wait for #73/#74 (or build on top of them); the rest start from `main`.

Waves: **1** = 1, 2, 3 · **2** = 4, 5, 6 · **3** = 7, 8, 9, 10a, 11, 12, 13, 14a · **4** = 10b, 14b,
15 · **5** = 16. Critical path: 1 → 4/5 → 9 → 15 → 16.

## Not in this project

Web screens, achievements, repairing old partner data, workout notes, muscle-balance view,
per-profile PINs, a pick list for custom exercises' muscle group.
