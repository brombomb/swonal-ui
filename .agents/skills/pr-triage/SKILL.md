---
name: pr-triage
description: >-
  Triage open GitHub pull requests into Ready to Merge, Needs Small Tweaks, and
  Bigger Push buckets using CI status, mergeability, diff size, and unresolved
  review threads. Use when the user asks to check open PRs, see what is ready
  to merge, or triage the PR backlog.
---

# PR Triage

Quickly audit all open GitHub pull requests and categorize them by how close they are to merging.

## Prerequisites

- Requires `gh` CLI authenticated with access to the repository.
- Read-only by default: **never** merge, close, rebase, or push to any PR unless the user explicitly asks.

## Workflow

1. **Run the triage script** to fetch and classify open PRs in a single pass:
   ```bash
   python3 .agents/skills/pr-triage/scripts/triage_prs.py
   ```
   (Use `--limit <N>` if there are more than 100 open PRs, or `--format json` if you need structured fields.)

2. **Inspect blockers for actionable PRs** in **Needs Small Tweaks** (or any ambiguous **Bigger Push** PR) so you can report exact causes instead of generic counts:
   ```bash
   python3 .agents/skills/pr-triage/scripts/triage_prs.py --details <PR_NUMBER>
   ```
   This surfaces failing check names/URLs and unresolved review thread locations/snippets (e.g., CodeRabbit or human review comments).

3. **Present the triage report** grouped into the three buckets:
   - **Ready to Merge**: Clean merge, all checks passing, no unresolved review threads, not a draft.
   - **Needs Small Tweaks**: Minor or localized blockers (e.g., behind base branch, small merge conflict, 1–2 failing checks, or a few unresolved review threads) with the exact blocker and suggested next step.
   - **Bigger Push**: Drafts, `CHANGES_REQUESTED`, large/conflicting diffs, many failing checks, or heavy review feedback, with a brief explanation of why it's a larger lift.
