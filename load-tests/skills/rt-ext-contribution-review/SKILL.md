---
name: rt-ext-contribution-review
description: Use when asked whether RT should take over, accept or maintain a load-test feature contributed by another engineering team (for example dual region or physical tenants). Produces a verdict, alternatives table, gaps and risks, roadmap fit, ownership cost, asks for the author and next steps. Not a line-level code review.
---

# Assess a load test contribution from another team (assessment, not line review)

Answers "is this worth owning?", not "is every line correct?". A line-level code
review is a different task. Output is a short report to the requester. Nothing is posted to
GitHub unless the user asks and approves the exact text.

## Procedure

### 1. Read the PR, not just the description

- Read the description, the author's and reviewers' comments and the open threads. Note what is already
  decided and any stale `CHANGES_REQUESTED` state.
- Separate hand-written lines from generated ones (golden files, lockfiles) and say the ratio.
  `gh pr diff` fails above 300 files, so diff locally for a large PR.
- Read the changed scripts, Makefiles, workflows and chart files in full, not from the diff summary.

### 2. Check what the PR touches around it

- Places that still assume a single namespace or name (links, summaries, status, delete, TTL cleanup).
- Version coverage and what a backport needs.
- Test strategy: what the tests prove and what they do not (golden files prove rendering, not behavior).
- Docs and skills that need an update (`load-tests/setup/README.md`, `load-test-ops`).
- New mode: apply review check 7 of `.github/instructions/load-tests.instructions.md`; it is the
  contributor-facing rule, so the skill does not restate it. Verify the evidence: the run link is of the
  head commit, exercised the changed path, and its result was checked, not just a green workflow. No run,
  or a run of an older head, means "it works" is unverified: say so and make a run a step before merge.
  Check that the daily or weekly choice matches the intent.
- A failing smoke job is not dismissed as a flake without evidence: compare with other runs of the same
  workflow and read the failing step.

### 3. Place it on the roadmap

- Find the epics and open issues the PR serves or blocks: the RT board (`camunda` project 202),
  `component/load-test-setup`, `component/load-tester` and `rt/*` issues, the PR thread, Slack.
- One line per epic: serves, unblocks, overlaps or conflicts. If nothing is found, say so; do not invent epics.

### 4. Write the report

Use exactly these sections, in this order. Lead with the verdict.

1. **Verdict**: one of `LGTM`, `LGTM with follow-ups`, `Changes needed`, `Do not take over`, plus one sentence why.
2. **What it does and why**: 3 to 5 bullets. Include hand-written vs generated line counts.
3. **Alternatives**: a table with columns Option, Pros, Cons. Always include the current approach as
   the first row. Include "do nothing" if it is a real option.
4. **Gaps and risks**: split into functional gaps, operational gaps (cleanup, cost, failure modes),
   and maintenance risk (coupling to chart or scenario internals, copied defaults, generated-file churn).
   Mark anything unverified as unverified.
5. **Roadmap fit**: epics and open topics from step 3.
6. **Ownership cost**: who maintains it, what breaks on chart or version bumps, and whether it
   blocks other directions. This answers "is the complexity worth it".
7. **Asks for the author**: a short, paste-ready list for the contributor, one line per failed review
   check of `.github/instructions/load-tests.instructions.md` (for example "add a weekly job or link a
   follow-up issue", "run the head commit and link the run"). No verdict wording and no ownership
   talk. Nothing is posted without the user's approval of the exact text.
8. **Next steps**: before merge, and after merge. Concrete and ordered. Include the review-state
   cleanup (rebase, stale requested changes) when relevant.

### 5. Verdict rules

- `LGTM`: no functional gap that makes results misleading, ownership cost is proportionate, no open blocker,
  and a new load test mode passes review check 7 in full, including its integration into the daily or
  weekly tests. Never `LGTM` a change to the install or run path without a checked run of the PR's
  head commit.
- `LGTM with follow-ups`: sound approach, gaps are documented or cheap to fix after merge. For a new
  mode, only a missing integration into the daily or weekly tests qualifies, and only with the
  follow-up issue linked in the PR.
- `Changes needed`: a gap can produce wrong or misleading load test results, or a workflow path
  breaks. For a new mode this also covers any other failed review check 7: no manual run of the
  head commit, no integration and no follow-up issue, or a fit failure.
- `Do not take over`: the maintenance cost exceeds the value, or it blocks a planned direction.

## Rules

- Ground every claim in code, comments or command output. Mark uncertainty.
- Keep the report short. Tables only where they compare options. No em-dashes or en-dashes.
- Do not post, approve or request changes on GitHub without the user's explicit approval of the exact text.
- Do not name customers in anything that may be posted.
- Offer one short "could also do" line at the end, for example checking one unverified workflow path.
