#!/usr/bin/env python3
"""Fetch and triage open GitHub PRs into Ready to Merge, Needs Small Tweaks, and Bigger Push."""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import time
from typing import Any

LIST_QUERY = """
query($owner: String!, $repo: String!, $cursor: String) {
  repository(owner: $owner, name: $repo) {
    pullRequests(states: OPEN, first: 25, after: $cursor, orderBy: {field: UPDATED_AT, direction: DESC}) {
      pageInfo {
        hasNextPage
        endCursor
      }
      nodes {
        number
        title
        url
        isDraft
        createdAt
        updatedAt
        headRefName
        baseRefName
        additions
        deletions
        changedFiles
        mergeable
        mergeStateStatus
        reviewDecision
        author {
          login
        }
        reviewThreads(first: 50) {
          nodes {
            isResolved
            isOutdated
          }
        }
        commits(last: 1) {
          nodes {
            commit {
              statusCheckRollup {
                state
                contexts(first: 50) {
                  nodes {
                    __typename
                    ... on CheckRun {
                      name
                      status
                      conclusion
                    }
                    ... on StatusContext {
                      context
                      state
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}
"""

DETAILS_QUERY = """
query($owner: String!, $repo: String!, $number: Int!) {
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $number) {
      number
      title
      url
      isDraft
      mergeable
      mergeStateStatus
      reviewDecision
      headRefName
      baseRefName
      additions
      deletions
      changedFiles
      reviewThreads(first: 50) {
        nodes {
          isResolved
          isOutdated
          path
          line
          comments(first: 1) {
            nodes {
              author {
                login
              }
              body
            }
          }
        }
      }
      commits(last: 1) {
        nodes {
          commit {
            statusCheckRollup {
              state
              contexts(first: 50) {
                nodes {
                  __typename
                  ... on CheckRun {
                    name
                    status
                    conclusion
                    detailsUrl
                  }
                  ... on StatusContext {
                    context
                    state
                    targetUrl
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}
"""

FAIL_CONCLUSIONS = {"FAILURE", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE", "CANCELLED"}
PASS_CONCLUSIONS = {"SUCCESS", "NEUTRAL", "SKIPPED"}


def run_gh(args: list[str]) -> str:
    for attempt in range(3):
        proc = subprocess.run(["gh", *args], capture_output=True, text=True)
        if proc.returncode == 0:
            return proc.stdout
        err = proc.stderr.strip()
        if attempt < 2 and any(code in err for code in ("HTTP 502", "HTTP 503", "HTTP 504")):
            time.sleep(1.5 * (attempt + 1))
            continue
        print(f"Error running gh {' '.join(args)}:\n{err}", file=sys.stderr)
        sys.exit(proc.returncode or 1)
    return ""


def get_repo_owner_name() -> tuple[str, str]:
    out = run_gh(["repo", "view", "--json", "nameWithOwner", "-q", ".nameWithOwner"]).strip()
    if "/" not in out:
        print(f"Could not determine owner/repo from: {out}", file=sys.stderr)
        sys.exit(1)
    owner, repo = out.split("/", 1)
    return owner, repo


def summarize_checks(pr: dict[str, Any]) -> tuple[list[str], list[str], int]:
    """Return (failed_names, pending_names, passed_count)."""
    commits = pr.get("commits", {}).get("nodes", [])
    if not commits:
        return [], [], 0
    rollup = commits[0].get("commit", {}).get("statusCheckRollup")
    if not rollup:
        return [], [], 0

    failed: list[str] = []
    pending: list[str] = []
    passed = 0

    for ctx in rollup.get("contexts", {}).get("nodes", []):
        kind = ctx.get("__typename")
        if kind == "CheckRun":
            name = ctx.get("name", "unknown")
            status = ctx.get("status", "")
            conclusion = ctx.get("conclusion") or ""
            if status != "COMPLETED":
                pending.append(name)
            elif conclusion in FAIL_CONCLUSIONS:
                failed.append(f"{name} ({conclusion})")
            elif conclusion in PASS_CONCLUSIONS:
                passed += 1
            else:
                pending.append(f"{name} ({conclusion or status})")
        elif kind == "StatusContext":
            name = ctx.get("context", "unknown")
            state = ctx.get("state", "")
            if state in ("FAILURE", "ERROR"):
                failed.append(f"{name} ({state})")
            elif state in ("PENDING", "EXPECTED"):
                pending.append(name)
            elif state == "SUCCESS":
                passed += 1

    return failed, pending, passed


def classify_pr(pr: dict[str, Any]) -> dict[str, Any]:
    number = pr["number"]
    title = pr["title"]
    url = pr["url"]
    is_draft = bool(pr["isDraft"])
    mergeable = pr.get("mergeable") or "UNKNOWN"
    merge_state = pr.get("mergeStateStatus") or "UNKNOWN"
    review_decision = pr.get("reviewDecision") or ""
    additions = pr.get("additions") or 0
    deletions = pr.get("deletions") or 0
    changed_files = pr.get("changedFiles") or 0
    diff_lines = additions + deletions
    author = (pr.get("author") or {}).get("login", "unknown")
    updated_at = (pr.get("updatedAt") or "")[:10]

    threads = pr.get("reviewThreads", {}).get("nodes", [])
    unresolved_threads = sum(1 for t in threads if not t.get("isResolved") and not t.get("isOutdated"))

    failed_checks, pending_checks, passed_checks = summarize_checks(pr)

    reasons: list[str] = []
    if is_draft:
        reasons.append("Draft PR")
    if mergeable == "CONFLICTING":
        reasons.append("Merge conflicts")
    elif mergeable == "UNKNOWN":
        reasons.append("Mergeability unknown")
    if merge_state == "BEHIND":
        reasons.append("Behind base branch")
    elif merge_state == "DIRTY" and mergeable != "CONFLICTING":
        reasons.append("Dirty merge state")
    if review_decision == "CHANGES_REQUESTED":
        reasons.append("Changes requested")
    elif review_decision == "REVIEW_REQUIRED":
        reasons.append("Approval required")
    if failed_checks:
        reasons.append(f"{len(failed_checks)} failing check(s): {', '.join(failed_checks[:3])}")
    if pending_checks:
        reasons.append(f"{len(pending_checks)} pending check(s)")
    if unresolved_threads:
        reasons.append(f"{unresolved_threads} unresolved review thread(s)")
    if merge_state == "BLOCKED" and not reasons:
        reasons.append("Blocked by branch protection")

    # Determine bucket
    is_medium_conflict = mergeable == "CONFLICTING" and (diff_lines > 600 or changed_files > 15)

    if (
        not is_draft
        and mergeable == "MERGEABLE"
        and merge_state in ("CLEAN", "HAS_HOOKS")
        and review_decision != "CHANGES_REQUESTED"
        and not failed_checks
        and not pending_checks
        and unresolved_threads == 0
    ):
        bucket = "ready"
        if not reasons:
            reasons.append(f"All {passed_checks} checks passing, clean merge")
    elif (
        is_draft
        or review_decision == "CHANGES_REQUESTED"
        or len(failed_checks) >= 3
        or unresolved_threads > 5
        or is_medium_conflict
    ):
        bucket = "bigger_push"
    else:
        bucket = "small_tweaks"

    return {
        "number": number,
        "title": title,
        "url": url,
        "author": author,
        "branch": pr.get("headRefName", ""),
        "updatedAt": updated_at,
        "isDraft": is_draft,
        "mergeable": mergeable,
        "mergeStateStatus": merge_state,
        "reviewDecision": review_decision,
        "changedFiles": changed_files,
        "additions": additions,
        "deletions": deletions,
        "unresolvedThreads": unresolved_threads,
        "failedChecks": failed_checks,
        "pendingChecks": pending_checks,
        "passedChecks": passed_checks,
        "bucket": bucket,
        "reasons": reasons,
    }


def fetch_all_open_prs(owner: str, repo: str, limit: int) -> list[dict[str, Any]]:
    prs: list[dict[str, Any]] = []
    cursor: str | None = None
    while len(prs) < limit:
        args = [
            "api",
            "graphql",
            "-f",
            f"query={LIST_QUERY}",
            "-F",
            f"owner={owner}",
            "-F",
            f"repo={repo}",
        ]
        if cursor:
            args.extend(["-F", f"cursor={cursor}"])
        data = json.loads(run_gh(args))
        pr_conn = data["data"]["repository"]["pullRequests"]
        prs.extend(pr_conn["nodes"])
        page_info = pr_conn["pageInfo"]
        if not page_info["hasNextPage"] or len(prs) >= limit:
            break
        cursor = page_info["endCursor"]
    return prs[:limit]


def print_pr_details(owner: str, repo: str, number: int) -> None:
    data = json.loads(
        run_gh(
            [
                "api",
                "graphql",
                "-f",
                f"query={DETAILS_QUERY}",
                "-F",
                f"owner={owner}",
                "-F",
                f"repo={repo}",
                "-F",
                f"number={number}",
            ]
        )
    )
    pr = data["data"]["repository"]["pullRequest"]
    if not pr:
        print(f"PR #{number} not found.", file=sys.stderr)
        sys.exit(1)

    print(f"# PR #{pr['number']}: {pr['title']}")
    print(f"- URL: {pr['url']}")
    print(
        f"- State: draft={pr['isDraft']}, mergeable={pr['mergeable']}, "
        f"mergeState={pr['mergeStateStatus']}, reviewDecision={pr['reviewDecision'] or 'NONE'}"
    )
    print(f"- Diff: {pr['changedFiles']} files (+{pr['additions']}/-{pr['deletions']})")

    commits = pr.get("commits", {}).get("nodes", [])
    if commits and commits[0]["commit"].get("statusCheckRollup"):
        contexts = commits[0]["commit"]["statusCheckRollup"]["contexts"]["nodes"]
        failing = []
        pending = []
        for c in contexts:
            if c.get("__typename") == "CheckRun":
                if c.get("status") != "COMPLETED":
                    pending.append(f"{c['name']} ({c['status']})")
                elif c.get("conclusion") in FAIL_CONCLUSIONS:
                    failing.append(f"{c['name']} ({c['conclusion']}) -> {c.get('detailsUrl', '')}")
            elif c.get("__typename") == "StatusContext":
                if c.get("state") in ("FAILURE", "ERROR"):
                    failing.append(f"{c['context']} ({c['state']}) -> {c.get('targetUrl', '')}")
                elif c.get("state") in ("PENDING", "EXPECTED"):
                    pending.append(f"{c['context']} ({c['state']})")
        if failing:
            print("\n## Failing Checks")
            for item in failing:
                print(f"- {item}")
        if pending:
            print("\n## Pending Checks")
            for item in pending:
                print(f"- {item}")

    threads = [
        t
        for t in pr.get("reviewThreads", {}).get("nodes", [])
        if not t.get("isResolved") and not t.get("isOutdated")
    ]
    if threads:
        print(f"\n## Unresolved Review Threads ({len(threads)})")
        for t in threads:
            loc = f"{t.get('path') or 'file'}:{t.get('line') or '?'}"
            comments = t.get("comments", {}).get("nodes", [])
            if comments:
                author = (comments[0].get("author") or {}).get("login", "unknown")
                raw_body = comments[0].get("body") or ""
                clean_body = re.sub(r"<!--.*?-->", "", raw_body, flags=re.DOTALL)
                clean_body = re.sub(r"<[^>]+>", "", clean_body)
                snippet = " ".join(clean_body.split())[:220]
                print(f"- `{loc}` (@{author}): {snippet}")
            else:
                print(f"- `{loc}`")


def print_markdown(classified: list[dict[str, Any]]) -> None:
    buckets = {
        "ready": ("Ready to Merge", []),
        "small_tweaks": ("Needs Small Tweaks", []),
        "bigger_push": ("Bigger Push", []),
    }
    for item in classified:
        buckets[item["bucket"]][1].append(item)

    print(
        f"Total open PRs scanned: {len(classified)} | "
        f"Ready: {len(buckets['ready'][1])} | "
        f"Small Tweaks: {len(buckets['small_tweaks'][1])} | "
        f"Bigger Push: {len(buckets['bigger_push'][1])}\n"
    )

    for key in ("ready", "small_tweaks", "bigger_push"):
        heading, items = buckets[key]
        print(f"## {heading} ({len(items)})")
        if not items:
            print("- None\n")
            continue
        for p in items:
            size = f"{p['changedFiles']}f +{p['additions']}/-{p['deletions']}"
            reason_str = "; ".join(p["reasons"])
            print(f"- **#{p['number']}** {p['title']} (`{size}`, updated {p['updatedAt']}) — {reason_str}")
        print()


def main() -> None:
    parser = argparse.ArgumentParser(description="Triage open GitHub PRs.")
    parser.add_argument("--limit", type=int, default=100, help="Max open PRs to fetch (default: 100)")
    parser.add_argument("--format", choices=("markdown", "json"), default="markdown")
    parser.add_argument("--details", type=int, help="Show detailed blockers for a single PR number")
    args = parser.parse_args()

    owner, repo = get_repo_owner_name()
    if args.details:
        print_pr_details(owner, repo, args.details)
        return

    raw_prs = fetch_all_open_prs(owner, repo, args.limit)
    classified = [classify_pr(pr) for pr in raw_prs]
    if args.format == "json":
        print(json.dumps(classified, indent=2))
    else:
        print_markdown(classified)


if __name__ == "__main__":
    main()
