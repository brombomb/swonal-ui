# Writing a coach script

For an AI agent (or a person) that plans workouts and wants the kiosk's coach to talk the lifter through them. [COACH_SCRIPT.md](COACH_SCRIPT.md) has the fields and the exact moment each line plays; this page is about what to write.

The style below comes from many rounds of listening during real workouts and fixing what sounded wrong. Start from it, then change the voice to suit your lifter.

## Steps

1. Read the lifter's plan, history and equipment. Get the exercises from `list_exercises`: each has its attachment, sides and arm height.
2. Write the workout first (moves, sets, rests, setup times), then the lines.
3. Go through [Before you save](#before-you-save).
4. Show the lifter the whole script in the order it will be heard, and wait for their yes.
5. Save it with `create_custom_workout` or `update_workout_template`. When you update a routine, read it first and send every block back whole: a line you leave out is gone.
6. The lifter turns on **Spoken Cues** and picks a **Cue Voice**. With the optional [cue-voice](../packages/cue-voice/README.md) service the lines are recorded before the workout; without it the kiosk's own voice reads them.

Don't guess what you don't know (equipment, an injury, the next workout). Ask, or leave the line out.

## The coach

- Calm, sure, few words. Tells, doesn't ask.
- One step ahead: says what's coming, never describes what the lifter is doing now.
- Friendly, not over the top. Praise only when something is finished.
- Silence is the default. If a line doesn't help the next minute, leave it out.

## What to write for each moment

About 15 characters take a second to say.

| Field | Say | Keep it under |
|---|---|---|
| `intro` | An opener, the workout's name, focus and length. Then the goal, and the equipment for the first group | 4 short entries |
| `setup` | A group's first set only: what stays, what changes, for which move | 150 characters |
| `go` | The movement and the reps. Last set or round: only that it's the last, and the reps | 90 characters |
| `feel` | A move's first set only: one thing to feel or one form cue | 60 characters |
| `next` | "Two more", then what comes after. Leave it out if the same move comes again with nothing to change | 75 characters |
| `fact` / `spareFact` | One true, surprising fact that finishes its own story. `fact` is for its date, `spareFact` for any day | 220 characters |
| `finish` | Well done, where this sits in the program, what's next | 2 short entries |

## Patterns

- **New group:** `next` on the set before names it, `setup` gives the equipment. Don't repeat one in the other.
- **Superset or circuit:** name every move ("Next superset is bench press and seated rows"). Inside it, `next` names the move that follows.
- **A change inside a group** (attachment, bench, stance, facing): call it in `next`, also in the last round.
- **Straight sets:** nothing between sets of the same move. The final one is "Last set. Ten reps."
- **One side at a time:** a set done on both sides has one entry. `setup` and `feel` play on the first side, `go` on both, `next` on the second. So write a `go` that fits either side.
- **Sets off the machine** (step-ups, floor work): there is no rep count, so `next` plays when the set is logged. Write it without "Two more".
- **A fact needs room:** it plays in the longest setup time after the first, 10 seconds after `setup`. Give that block about 60 seconds or more.
- **More than one day:** give `coachDays` one entry per date, with a different `intro` each time, and one without a date for any other day.

## Say this, not that

| Not | Say | Why |
|---|---|---|
| "Twelve reps at ten pounds" | "Twelve reps, let's go" | The weight is on the dial, and it can change |
| "Arms low" | "Set the machine arms low" | "Arms" alone sounds like a body cue |
| "Good, now turn around and pick up the handle" | "Good work, other side" | No play-by-play |
| "1896", "12 reps" | "eighteen ninety-six", "twelve reps" | Voices read digits in odd ways |
| "Good morning" | "Good to see you" | The workout may be done at any time |
| "Then... then... then..." | One "then" | Repetitive when heard |
| The same opener every time | A new one each time | The lifter hears it every week |
| Medical promises, or pushing through pain | "Stop if it hurts", or nothing | The coach can't see the lifter |

Don't use "weight off" or "weight on" in a line: Swonal listens for those as voice commands, and changes them before they are spoken.

## Before you save

1. Every `next` that starts with "Two more" names what really comes next.
2. Every equipment change is called, and matches the attachment and arm height of the move it is for.
3. No digits, no weights, no time of day.
4. Each line fits its length, and no two lines in a row start the same way.
5. The last group, round and set are called the last.
6. The fact is checked against a source.
7. Dates, the week and the next workout match the program.
8. You read it from top to bottom, out loud or in your head, at speaking speed.

## Example

A made-up full-body workout: a pair of straight sets, a superset, and a move done one side at a time. The weights are placeholders. Choose them for the lifter, and start light.

These are the `blocks` to send:

```json
[
  {
    "blockType": "STRAIGHT_SET",
    "restSeconds": 45,
    "setupSeconds": 45,
    "coachDays": [
      {
        "intro": [
          "Good to see you. Today is Full Body One, about twelve minutes.",
          "This week is about smooth reps, so leave a couple in the tank.",
          "Goblet squats first. Both handles, machine arms set low."
        ],
        "spareFact": "Here's one. At the first modern Olympics, in eighteen ninety-six, nobody won gold. First place got a silver medal and an olive branch.",
        "finish": [
          "That's the workout. Nice, steady work.",
          "Full Body Two is next. Rest up."
        ]
      }
    ],
    "items": [
      {
        "exerciseId": "42b53f90-853d-5c59-a602-2095abe76982",
        "sets": 2,
        "targetReps": 10,
        "targetWeightLb": 10,
        "coach": [
          { "go": "Ten reps. Sit down between your heels.", "feel": "Chest tall, weight in your whole foot." },
          { "go": "Last set. Ten reps.", "next": "Two more. Next superset is bench press and seated rows." }
        ]
      }
    ]
  },
  {
    "blockType": "SUPERSET",
    "restSeconds": 20,
    "setupSeconds": 75,
    "items": [
      {
        "exerciseId": "c8c570ef-f6a7-504c-9db3-d16cb88ab3cd",
        "sets": 2,
        "targetReps": 10,
        "targetWeightLb": 10,
        "coach": [
          {
            "setup": "Good squats. Keep the handles, leave the machine arms set low, and bring the bench in.",
            "go": "Ten presses, nice and even.",
            "feel": "Shoulder blades tucked under you.",
            "next": "Two more, then a quick transition to seated rows."
          },
          { "go": "Last round. Ten reps.", "next": "Two more, then your last rows." }
        ]
      },
      {
        "exerciseId": "9e59e19e-0a82-5578-9c81-138d4381281c",
        "sets": 2,
        "targetReps": 10,
        "targetWeightLb": 10,
        "coach": [
          {
            "go": "Pull to your lower ribs. Ten reps.",
            "feel": "Squeeze between your shoulder blades.",
            "next": "Two more, then back to the bench."
          },
          { "go": "Ten to finish the rows.", "next": "Two more. Last one is the Pallof press, each side." }
        ]
      }
    ]
  },
  {
    "blockType": "STRAIGHT_SET",
    "restSeconds": 30,
    "setupSeconds": 60,
    "items": [
      {
        "exerciseId": "337029cf-0225-57e9-93a3-3af7c6c4ae5c",
        "sets": 1,
        "targetReps": 10,
        "targetWeightLb": 5,
        "coach": [
          {
            "setup": "Superset done. Move the bench away, set the machine arms to chest height, and take one handle.",
            "go": "Press straight out, ten reps.",
            "feel": "Don't let the cable turn you.",
            "next": "Two more, then you're done."
          }
        ]
      }
    ]
  }
]
```

With `create_custom_workout`, send them with the lifter's `userId`, a `name` and `unit: "LB"` (these weights are pounds). In this example the fact plays while the bench is brought in.
