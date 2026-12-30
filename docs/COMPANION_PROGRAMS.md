# Training programs in the companion

## Import from a phone

Program controls require a compatible trainer or a Home Server with the programs API. Older servers still support ordinary workouts. A running interval follows the active set across tabs. Use Start for bodyweight work or when already under load.

1. Open the trainer's companion in your phone browser and select the lifter. Tap the calendar next to your profile, then **Import catalog**. When connected to a sync server, use **Workouts** instead.
2. Select a trusted version 3 SQLite catalog (.db) or its ZIP file directly. A ZIP contains one root database and can include [movement animations](PROGRAM_UPLOAD.md). Demos replace generic category diagrams. Verified V1 demos can upgrade matching legacy clips. Custom media stays in place. Both the upload and the combined extracted files must fit within 128 MiB. Choose **Import to trainer** or **Import to server**. This adds to the connected device for all profiles. When server sync is enabled, missing programs transfer automatically between compatible peers.
3. Review the added counts. Existing program and workout IDs keep their saved versions. Shared workouts appear once. Only workouts linked to programs and missing movements used by those workouts are added. The package can include new exercises, including their instructions and a compatible V1 setup. User edits and deleted movements are preserved. If a movement is unavailable, check for a deleted exercise or a conflicting name.
4. Select **Program library** to browse and enroll or **Workouts** to search by title, program, area or difficulty. On the trainer, choose **Browse standalone workouts**. Choosing the next scheduled catalog workout uses the active program’s routine and earns credit on completion, even early. Other selections use a separate archived routine and leave progress unchanged. Neither action enrolls you.

Imported workouts with individual set prescriptions can be viewed from **Saved Routines → View set targets** and started in the companion. The generic routine editor remains available for ordinary routines. The companion refuses incomplete per-set arrays before starting and advertises its per-set playback capability when requesting a session.

The database is supplied separately. You can always use **Create Your Own** without it.

## Browse the library

Open the calendar and choose **Program library**. Swipe through each goal or choose **View all**. Tap the program count to see the full list. Search by title, exercise or goal, or use **A–Z** to jump to an initial. Exercise search requires a trainer or server with the movement index.

**Level**, **Length** and **Days/week** are always visible. **All filters** adds goal, training type, maximum session time, body area and gear to exclude. Saved filters follow the selected profile between the companion and trainer. Search text, the A–Z selection and the open tab remain local. **Reset** clears them. **My programs** returns to your calendar.

## Enroll from the companion

On the companion, use the calendar button next to your profile. Find a program and select **Start program** or **Start or resume program**. This enrolls the active lifter and starts the next workout through the normal workout flow. In Settings the action queues it for the trainer. **Use my saved routines** remains available for a custom version.

## Build a program

1. Select the lifter. Save their routines first.
2. On the trainer, open **Calendar → Create Your Own**. On a phone, open **Builder** (or **Workouts** on a sync server) and choose **New program**. The web settings page also has a program builder.
3. Enter a name, optionally add a description and level, then choose routines in training order. On the trainer, the preview updates as you add routines or choose preferred training days. Select a day and tap **View workout** to check its exercises. Add a new week or repeat the last week. Each week can have 1–7 training days. A program can span 1–52 weeks.
4. Save and expand the program to review the weeks. **Start next** uses the normal workout flow. In Settings, **Queue next** sends the routine to the trainer. Saving alone never starts a workout.

## Manage a run

Creating a program or enrolling in a new library program makes it active and pauses the previous run for that lifter. Resume switches back. Leave retains the run in history. To start a program you left, open that run and select Restart. Restart or repeat creates a fresh run of the original schedule with the same preferred weekdays. Previous logs, skips, substitutions and dates stay with the old run. You can still do other workouts at any time.

**Delete** removes a program, its schedule and its progress for good, after a confirmation. Logged workouts stay in History and no routine is deleted. The deletion reaches the trainer with the next sync. If you delete the active run, no other run starts by itself.

Open **Schedule & exercise changes** in the expanded program. Choose training weekdays or clear them for the recommended schedule. Applying a new weekly schedule resets individual date overrides. The calendar uses local dates. Missed days roll to the next eligible day. Preferred weekdays keep the first workout of each authored week at least a week apart, including after missed days. A one-off date can fall outside the preferred weekdays. The calendar keeps future sessions in order. Skip advances the next slot without recording a workout. A separately scheduled extra uses a private copy of the routine so it cannot satisfy a regular program slot.

Replace an exercise in a single upcoming workout or from that workout onward. Choices require matching equipment, primary muscle group, side behavior, tracking and location. Swonal creates archived copies only for affected slots. The new movement uses its own personalized load. The source library and original routine are preserved.

**Favorites** and the last 20 distinct programs in **Recent** follow the selected profile. The companion and trainer refresh an open library about every 1.5 seconds on a direct connection. With a Home Server, allow time for the trainer to sync. Each browser merges its old favorites and recent entries on first connection. Existing trainer selections take priority for saved filters. If a connection fails, the browser saves pending preference edits locally and retries when the calendar is reopened or reconnects. The favorite flag on an enrolled run is separate and travels with the plan. **Recommended** prioritizes unseen programs, the lifter's previous level, favorites, recent activity and signs of strength progress. Use the filters for goals, session length, days, areas and available gear. The ranking uses recent muscle activity from the readiness model to favor less frequent schedules after a high training load. Reminders appear in the app on the training calendar. There is no background push notification service.

### Set targets

Expand a scheduled workout to inspect set numbers, reps or time, load percentages, modes and any notes. During playback, the companion applies each entry in a routine item's optional `setTargets` in order, including its own rest. Supersets and circuits still alternate exercises by round. Older items repeat their existing targets. The routine builder shows grouped prescriptions as read-only so a single edit cannot replace several different targets.
