# A routine's spoken coach

A routine can carry a script: what the kiosk's coach says at each moment of the workout. It is written ahead of time with the plan (over MCP, by an AI coach, or in the routine's JSON) and spoken with **Spoken Cues** on. Nothing extra is shown on the workout screen. A routine without a script keeps the ordinary Spoken Cues.

How to write a good one, with a full example: [COACH_SCRIPT_GUIDE.md](COACH_SCRIPT_GUIDE.md). A connected agent gets the same page from the `get_coach_script_guide` tool.

## Where it goes

In a routine's blocks (`create_custom_workout`, `update_workout_template`, `POST/PUT /api/templates`):

| Field | On | Meaning |
|---|---|---|
| `setupSeconds` | block | Time to change equipment before the block's first set, 0 to 600. Replaces the rest after the block before. `restSeconds` stays between the block's own sets |
| `coach` | item | One entry per set, in order: `setup`, `go`, `feel`, `next` |
| `coachDays` | first block | The welcome, fun fact and finish by date: `date`, `intro`, `fact`, `spareFact`, `finish`. An entry without a `date` is for any other day |

A set done one side at a time (Side 1, then Side 2) has one `coach` entry: `setup` and `feel` play on the first side, `go` on both, `next` on the second.

## When it speaks

| Line | When |
|---|---|
| `intro` | The routine starts. The first setup time runs once it is done, or as soon as the weight goes on |
| `setup` | The set comes up, before the weight goes on |
| `fact` | In the longest setup time after the first, 10 seconds after its `setup` line, if the time left has room for it. Cut off by any other line. `spareFact` is used when the workout is done on another day |
| `go` | The weight goes on for the set. Not repeated if the weight goes off and back on mid-set |
| `feel` | Two reps in, or 8 seconds in with one rep done, or 15 with none counted, and at least a second after `go` ended. Skipped close to the end of a short set |
| `next` | Two reps left. If the set ends first, it is said once the set is logged, without its "Two more" |
| `finish` | The last set is logged |

For a set done off the Tonal there is no weight or rep count to go by: `go` comes when its setup time or rest ends, also when the countdown is skipped, or right after the `setup` line when there is no wait. `feel` comes 6 seconds later, and `next` when the set is logged, without a "Two more".

When setup time runs out the coach waits: no beep, no countdown.

Lines wait for the one before to end. Only `next` cuts in, because "two more" has to come on time. The `fact` gives way to any line, and so does a line of a set that was skipped. A safety cutout silences everything. Without the script's voice clips ready ([packages/cue-voice](../packages/cue-voice/README.md)), the kiosk's own voice reads the lines.
