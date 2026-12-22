# Training programs

A program belongs to one lifter. Each training day points to a saved routine, including its blocks, exercises and weight settings. The same routine can appear on multiple days. Changes you make to that routine apply the next time you use it. Archive a routine to hide it from the main list while keeping it usable in programs. Deleting it makes that day unavailable.

## Start from the library

Open **Programs → Choose a Program** on the trainer. Swipe through the cards in **Browse by goal** or tap **View all** to open a goal’s complete list. Tap the goal heading to return, or the program count to see every matching program in one list. Search, Level, Length and Days/week stay visible. **All filters** also shows Type, Goal, Max time, Includes and Exclude. The eight filters are saved on this trainer for the selected profile. **Reset** clears them, the search, the selected shelf and the title initial.

Search by title, goal or exercise name. Words can appear in any order. For example, **beginner deadlift** finds beginner plans with deadlifts. Exact titles appear first on the All shelf. Tap **A–Z** to narrow by initial or **#** for titles beginning with a number or symbol. **Jump to result** moves directly to a numbered row in groups of ten. **Back to library** restores your scroll position. Browsing keeps your current program active. Starting another program pauses the previous one. Use **My Programs** to review or resume saved programs.

The trainer shows the active unfinished program under the active profile. Select a week, swipe, or use the arrows. Day 1 starts on the enrollment date. Later weeks can appear if workouts move past the original schedule. Tap the week counter to return to today. Select a day and choose **View workout** to see logged exercises or preview a routine. Tap the program title to open the full calendar. **Start workout** launches the next unfinished workout. The calendar collapses during a session. The calendar stays hidden when there is no active program.

Library rows show the schedule and total workouts alongside the longest workout duration and difficulty. Open a row for the full program.

Swonal prepares each scheduled workout once and archives the generated templates so they stay out of the main routine list. They remain available to the local workout engine after the library file is removed. Enrollment is per lifter. Starting the same program again selects the latest run and its first unfinished workout. If chosen training days put the first workout in the future, enrollment can finish without launching a session. Completing it leaves a finished calendar.

The schedule follows the imported cadence relative to the local enrollment date. Custom weeks spread their workouts evenly across seven days. Each missed workout moves forward to today, shifting all later dates by the same number of days. A late completion preserves that delay. Finished days list the exercises actually logged for that lifter. Days without a scheduled session appear as rest. Reopen the calendar or refresh to recalculate dates.

Search by name and combine level, length, days per week, goal, training type, maximum session duration, included body area and excluded gear. Maximum duration uses the longest listed workout. Body area matches a program containing a workout tagged for that area. Equipment exclusions use the library's program accessory list.

## Build a program

1. Select the lifter. Save their routines first.
2. Prepare saved routines on the trainer or in the phone Builder or web Settings. On the trainer, open **Calendar → Create Your Own** to assemble them into a program.
3. Enter a name, optionally add a description and level, then choose routines in training order. On the trainer, the preview updates as you add routines or choose preferred training days. Select a day and tap **View workout** to check its exercises. Add a new week or repeat the last week. Each week can have 1–7 training days. A program can span 1–52 weeks.
4. Save and expand the program to review the weeks. **Start next** uses the normal workout flow. In Settings, **Queue next** sends the routine to the trainer. Saving alone never starts a workout.

## Manage a run

Creating a program or enrolling in a new library program makes it active and pauses the previous run for that lifter. Resume switches back. Leave retains the run in history. To start a program you left, open that run and select Restart. Restart or repeat creates a fresh run of the original schedule with the same preferred weekdays. Previous logs, skips, substitutions and dates stay with the old run. You can still do other workouts at any time.

**Delete** removes a program for good, after a confirmation. It works on any run: active, paused, left or finished. Logged workouts, sets and personal records stay in your history, and no routine is deleted. Routines prepared for a library program stay under **Archived**. If you delete the active run, no other run starts by itself. You can start the same library program again later. That makes a new run from Workout 1 with the kept routines, including any edits you made to them. If an earlier run of that program is still in your history, its library card shows that run. Open the run and choose Restart or Repeat for a fresh one.

Open **Schedule & exercise changes** in the expanded program. Choose training weekdays or clear them for the recommended schedule. Applying a new weekly schedule resets individual date overrides. The calendar uses local dates. Missed days roll to the next eligible day. A one-off date can fall outside the preferred weekdays. The calendar keeps future sessions in order. Skip advances the next slot without recording a workout. A separately scheduled extra uses a private copy of the routine so it cannot satisfy a regular program slot.

Replace an exercise in a single upcoming workout or from that workout onward. Choices require matching equipment, primary muscle group, side behavior, tracking and location. Swonal creates archived copies only for affected slots. The new movement uses its own personalized load. The source library and original routine are preserved.

**Favorites** and **Recent** on the library are per profile on this device. The favorite flag on an enrolled run is separate and travels with the plan. **Recommended** prioritizes unseen programs, the lifter's previous level, favorites, recent activity and signs of strength progress. Use the filters for goals, session length, days, areas and available gear. The ranking uses recent muscle activity from the readiness model to favor less frequent schedules after a high training load. Reminders appear in the app on the training calendar. There is no background push notification service.

## During and after a workout

Tap the time target on the trainer to start, pause or resume an interval. Cable intervals can start with engagement. Timed-only sets wait for fresh disengagement before automatic logging. The countdown never switches resistance on or off. A cable interval without counted reps needs manual logging. A timed bodyweight effort counts as one interval. With both a rep goal and a time, the regular rep flow controls logging. Tap the rest countdown to pause or resume. Start and edit workouts containing program-specific set prescriptions on the trainer. The browser’s existing routine player and editor support ordinary routines.

To resume an interrupted session on the trainer, open the active run with no other session running and choose **Resume interrupted workout**. The unfinished workout must have a matching sequence of logged steps and a fresh weight-off reading. Partner sessions are excluded from interrupted-session recovery. For Work In, both lifters should first enroll in the same imported program and reach the same unmodified day. Each lifter gets credit for their own logged sets in the owner's completed session.

Progress uses completed, undeleted sessions that started in the run's active windows and contain at least one live set for this lifter. Workouts count in sequence. You can finish the next workout before its scheduled date, either from the program or by starting the same routine from Saved Routines. Swonal matches the routine ID, so a different routine with the same name does not count. Free Lift, standalone calendar extras and later workouts done out of order stay in your workout history without advancing the program. Deleting history can reduce progress. The run report shows total loaded volume, training time, the percentage of processed slots trained, first and best loads, run bests and the previous completed run's volume. The trainer also uses local PR events and Strength Score history when available. Completing every day earns the all-workouts badge. Skips never earn credit toward the badge.

## Optional Tonal library

The trainer and server read a separate, private SQLite catalog offline. On the trainer, open **Calendar → Choose a Program** to search by name, view the schedule and inspect a day's sets. The workout engine preserves exercise order, warm-ups, rep targets, duration targets and explicit rest breaks. Round and repetition labels come from the source set. Each row executes once in source order. Imported cable steps use the active lifter’s saved weight for that exercise and rep target, then Free Lift memory, then a starting estimate from personal records. Without history they start at 5 lb. The standalone web server uses personal records because saved exercise preferences live on the trainer. Check the displayed load before lifting.

**Auto-Adjust Weights** in the trainer’s profile settings controls progression. When enabled, full-weight rep sets can update the saved weight under Swonal’s existing rules, including **First Set Only**. Warm-ups, discounted and timed intervals do not adjust the working weight. With progression off, the trainer still recalls personal weights. The imported percentage scales the working weight once. V1 limits apply to the total including dynamic resistance.

Each set selects Standard, Eccentric, Chains or Smart Flex with at most one assist. Drop Set uses V1 Burnout. The source supplies curve flags without modifier amounts, so Swonal uses its 25% default. Conflicting curves fall back to Standard with the available assist, and Spotter wins conflicting assists. Unsupported flags never enable experimental profiles. Bodyweight movements stay unweighted. On startup the original local catalog is needed to upgrade untouched older archived program workouts in place. Edited templates and completion history are preserved.

Administrators can also provision a catalog manually. Copy `program-library.db` to `packages/server-app/data/` or set `SWONAL_PROGRAM_LIBRARY_DB` to its absolute path for the server and stdio MCP. On Android the file belongs in the app's private `databases/` directory. Catalog transfers are separate from personal plan sync.

Each program has ordered week/day entries in `program_workouts`. Repeated workouts share one record in `workouts`. Its ordered `workout_sets` reference movements and can have several `set_modes`. The `movement_matches` table stores the Swonal catalog key and matching method. A match requires a unique normalized name or reviewed alias, compatible equipment and matching side behavior. The local engine resolves the key to a single active exercise. Unmatched movements retain their source names. Each rest applies only after the immediately preceding exercise. With the original catalog present, startup also corrects repeated rest breaks in unchanged archived library workouts.

### V1 movement coverage

A compatible catalog must contain complete Classic schedules with each movement either mapped to a V1 exercise or defined in the package using the [movement import format](../packages/catalog/README.md#including-new-exercises-in-a-version-3-program). This excludes Aero and Pilates-loop programs. The local engines accept the V1-only catalog (SQLite user version 3). If upgrading from a prototype catalog, replace the library file with a compatible V1 catalog on each device. The personal workout database stays separate.

Rest entries have no exercise ID. The shared [exercise catalog](../packages/catalog/README.md) describes how existing edits and deletions are preserved. A missing local exercise prevents enrollment and leaves no partial plan.

To audit a locally built catalog, run this query in SQLite. It counts each workout once even if the workout is repeated on the schedule.

```sql
SELECT matchMethod, count(*) AS entries, count(DISTINCT catalogKey) AS exercises
FROM set_details
GROUP BY matchMethod;
```

## Catalog sync

When server sync is enabled and both peers support catalog transfers, install a catalog once on either side. The trainer compares the server’s SHA-256 of the sorted program IDs with its own after a successful pull. Matching libraries need no additional requests. If the checksums differ, the trainer requests the list of IDs and exchanges temporary ZIPs containing only the missing programs and their dependencies.

Each side verifies the archive checksum before importing. Existing IDs keep their local versions, including any edits. This is an additive sync. It does not propagate removals or replace an existing program with a different version under the same ID. Oversized exchanges are split into smaller archives; when a single program exceeds the optional media budget, its workout data can be transferred without those clips. Transfer files are discarded after use. The trainer checks again after reconnecting or on the next sync if a transfer failed. Older peers still sync ordinary workout records independently. The trainer retains native program prescriptions locally while the server lacks program-target support. Workout history and set logs still sync, with native routine references restored when support returns. Existing older kiosks cannot start native program-specific templates stored by this release; after upgrading, the trainer performs a full pull to recover compatible data. Local backup and restore preserve program runs and library preferences. A Home Server release without program collections restores ordinary workout data only, and the trainer reports that limitation. Keep a current local backup before downgrading or restoring through an older server. JSON backups store native set targets separately so older readers see an empty, non-runnable routine; use a current trainer to restore the full prescription. Keep the original program catalog package for reinstalling the library.

## Companion exercise search

`GET /api/program-library/movements` returns a JSON object keyed by program ID with comma-separated movement names. The index uses matched Swonal names when available and excludes rest periods. An empty catalog returns `{}`. The companion can search all programs with one request.

## Shared program library preferences

`GET /api/program-library/shelf?userId=…` returns the profile's starred program IDs, 20 most recent distinct program IDs, saved filters and revision time. POST to the same endpoint with `action` set to `favorite` (id and enabled), `view` (id), `filter` (changed filters only), `reset` (all filters) or `merge` (legacy browser preferences). Clearing one filter uses an empty string. An enrolled run's favorite flag stays separate.

Home Server sync and restore bundles carry optional `programShelves` records. Newer profile preferences win by `updatedAtMs` when offline edits conflict. Older peers can omit this field.

## Deleting a program over the API

`DELETE /api/programs/{programId}?userId=…` on the trainer deletes a program under the same checks as the `POST /api/programs` actions. An optional `revision` query parameter refuses the request if the program changed since it was read. The answer is `{"deleted":true}`, also when the program was already deleted, or 404 for a program the lifter never had.

Sync and restore bundles carry deletions in an optional `programDeletions` array of `{id, userId, deletedAtMs}`. A deletion is final: a copy of that program from another device or an older backup is ignored, even with a newer `revision`, because devices raise revisions themselves when another run starts. A server confirms it stored deletions by returning `programDeletions` in `acceptedCounts`. Until then the trainer keeps them queued, and it queues a deletion again if a server sends the program back. The Home Server in this release does not store programs or deletions yet. One that does should send every deletion on each pull, because a trainer updated later has already moved its sync cursor past the older ones.

## Individual set targets

Enrollment stores consecutive sets of the same exercise as one routine item with an ordered `setTargets` array. Each entry can supply reps, seconds, a percentage of the lifter's working weight, a mode and modifier, rest, and a short note. The item’s `sets` count matches the array length. Older items without an array repeat their original values. The routine builder displays variable prescriptions as a read-only list.

On startup the trainer can regroup an archived program workout when its original catalog is present and the saved blocks still match the old generator. This keeps the existing template ID, workout history and schedule. No replacement ZIP is needed.
