# release-notes action

Shared tooling for the release-notes pipeline (epic
[#53605](https://github.com/camunda/camunda/issues/53605)). One TypeScript
package; its first two entrypoints import **one** reference parser:

- `lint/` — the **PR-gate** ([#53593](https://github.com/camunda/camunda/issues/53593)):
  validates that a PR links a tracked issue (or opts out) and lints its title;
  files a blocking review and syncs a `no-issue` label. Live now, **enforcing** (fails the job).
- `generate/` — the **release-notes generator**
  ([#57713](https://github.com/camunda/camunda/issues/57713)): builds the changelog
  from the PRs shipped in a release range. Live for 8.10 patch releases, a shadow
  run beside zcl for every other release. Documented in full in
  **[GENERATOR.md](GENERATOR.md)** — read that one when a release job fails, or when
  a release's notes are missing something or carry something they should not.
- `apply/` — reads the generator's `labels.json`. As a dry run it compares the
  planned `version:<tag>` labels with the ones already applied; with
  `dry-run=false` it adds the missing labels. Documented in
  [GENERATOR.md § The apply dry run](GENERATOR.md#the-apply-dry-run).

The rest of this file is about the gate.

## Why this exists

Linking a PR to a tracked issue used to be optional and unvalidated, so
features and fixes silently vanished from release notes (epic #53605, root
cause 4). The fix is to enforce the link at PR time using the **exact same
parser** the generator later uses to attribute PRs.

That shared parser is the whole point: if the gate and the generator parsed
differently, a PR could pass the gate and still be mis-attributed by the
generator. Because they import the same module, **a green gate becomes a
structural guarantee** that the generator will attribute the PR correctly.
Do not fork the parser logic — extend it in `src/` and both consumers benefit.

## What the gate does

The gate runs two checks (`gate.evaluateGate`) and reports a combined outcome.

**PR-issue link** — given a PR body:

1. Slice the `## Related issues` section (`extractSection`).
2. Extract every reference in it (`parseRefs`): closing keywords
   (`close/closes/closed`, `fix/fixes/fixed`, `resolve/resolves/resolved`),
   the custom `completes #N`, the `Backport of #N` marker (but `the backport
   of #N` or `not a backport of #N` is a bare `#N`), `relates to #N`
   (also `relate`/`related to`), bare `#N`, `owner/repo#N`, and full GitHub
   URLs.
3. Resolve each ref against the API (`resolver`): is it an issue, a PR, or
   missing? Is it cross-repo?
4. Decide PASS/FAIL (`policy`).

**Title** — lint the PR title against the active `commitlint.config.cjs` rules
(`title`): `type: subject` shape, `type` in the enum, lower-case, no scope,
header ≤ length. Skipped for bot authors (D16); their link/marker is still
validated. See [Title lint](#title-lint) and [Bot exemptions](#bot-exemptions).

Then it keeps a single blocking PR review (`review`) covering both checks,
and syncs the display-only `no-issue` label (`labels`) to the PR-issue-link
check alone.

### Decision table (PR-issue link)

|                             Situation                             | Result |
|-------------------------------------------------------------------|--------|
| Section links a **live issue** via a closing or contributor ref   | ✅ pass |
| Opt-out checkbox ticked (`This PR does not need a linked issue`)  | ✅ pass |
| **Backport** whose original PR is properly attributed (hop)       | ✅ pass |
| Author is an exempt bot (`renovate[bot]`) and nothing else passed | ✅ pass |
| Section links a **pull request** (message names it)               | ❌ fail |
| No satisfying ref **and** no opt-out                              | ❌ fail |

Cross-repo refs (`owner/repo#N`) never satisfy on their own. A bare `#N` **does**
count (contributor ref).

### Bot exemptions

Two separate sets in `src/title`, and they must stay separate:

- `BOT_TITLE_EXEMPT` — skips the **title** check for bots whose titles are
  machine-generated (D16). Their link/marker is still validated.
- `BOT_LINK_EXEMPT` — skips the **link** check. Currently `renovate[bot]` only:
  it opens PRs from its own template and will never tick the opt-out, and
  dependency bumps are not release-notes material.

`BOT_LINK_EXEMPT` must **never** be replaced by `BOT_TITLE_EXEMPT`. That set
contains `monorepo-devops-automation[bot]`, the author of every backport PR;
exempting it from the link check would skip the [backport hop](#backport-hop), so
backports would stop inheriting their original's issue and silently drop out of
the release notes — the exact failure this gate exists to prevent.

The link exemption is applied **after** the hop and only to a still-failing
link, so it is a fallback and never a bypass: a bot PR that does link an issue
keeps its real policy code (`section-closing`, not `bot-exempt`).

### Backport hop

A backport PR passes on its own `## Related issues` section if it has one
(manual backport template). Otherwise — the backport **bot** body carries only
`⤵️ Backport of #N`, no section — the gate follows that marker to the **original
PR** and validates *its* attribution (`deliveryPath: backportHop`). The backport
inherits the original's linked issue (C7); the `Backport of #N` marker is never
removed (the stale-backport tracker depends on it). The gate never reads the
backport's own body: if the original links no issue, put the backport's
`closes #N` under its own `## Related issues`. The generator also adds the
backport's own closing refs: from that section if it has one, otherwise from
anywhere in its body (see GENERATOR.md § 3).

The hop only fires when the link is otherwise **undeclared** — a section that
links a pull request is a hard error and is *not* rescued by an unrelated
`Backport of #N`. When the marker cannot be followed to an original PR the
message names why: it points at an **issue** (not a PR), it **doesn't resolve**
to anything in this repo, or it's **cross-repo** (`owner/other#N`, which this
action can't validate) — rather than folding into the generic "no linked issue"
message. If the original PR *can* be followed but its own section links a pull
request, the hop reports that as `pr-ref-in-section` too, not the generic
`unlinked-undeclared` — the two point the author at different fixes.

HTML comments and Markdown code (fenced and inline) are stripped before
parsing, so the PR template's own instructional `<!-- … closes #1234 … -->`
boilerplate, and an author quoting `` `closes #1234` `` as an example, are
never mistaken for a real ref or a ticked opt-out.

### Title lint

The title check reimplements the **active** `commitlint.config.cjs` rules
(`type-empty`, `type-case`, `type-enum`, `scope-empty`, `header-max-length`) as
a pure regex, so the action keeps **zero runtime dependencies** rather than
vendoring `@commitlint` into the committed bundle. `TITLE_TYPES` and `HEADER_MAX`
in `src/title` are the source of truth for `type-enum`/`header-max-length`;
`type-case` (lower-case) and `scope-empty` (always) are baked into the regex
and its surrounding checks instead. The action CI's drift-guard step compares
all four against `commitlint.config.cjs` and fails if any of them drift.

### Blocking review

With `blocking-review: 'true'` (and `can-write`), the gate keeps **one**
`REQUEST_CHANGES` review per PR, filed as `github-actions[bot]` and identified by
a hidden marker plus the bot login (`src/review`). It carries the failing
reasons and the fix, and it makes the required-reviews rule block the merge
without adding a required status check. The bot never approves.

- **fail** → file the review. If one is already active, edit its body in place
  when the reasons changed; if GitHub refuses the edit, dismiss it and file a
  new one.
- **fixed** (fail → pass) → dismiss the review, then rewrite it as a "✅ passed"
  note, so the collapsed review never shows a stale failure.
- **never failed** → no review at all, so the gate stays silent on the ~800 PRs
  that already link correctly.

When the PR-issue link check fails, the body also shows the expected
`## Related issues` section (tailored: a full example for a missing link, a
"link the issue, not the PR" hint for a PR ref). The example never shows on a
title-only failure. The body is otherwise terse — the failing reasons and a link
to [Causes and fixes](https://camunda.github.io/camunda/ci/#release-notes-pr-gate).

The way to clear the block is to fix the PR — link the issue, tick the opt-out
checkbox, or fix the title — and the gate dismisses its own review. A human
dismissal lifts the block only until the next push or PR edit while the check
still fails: only `CHANGES_REQUESTED` reviews count as active, so that run files
a new one. This is deliberate, so a dismissal cannot become a permanent bypass.
If "Restrict who can dismiss reviews" is ever enabled on the rulesets, the bot
must be on the allowlist, or it can no longer clear its own review. The gate
runs only for PRs into `main` and `stable/**`: a failing PR retargeted to any
other branch keeps its review, so dismiss it by hand. Fork PRs have no write
token, so no review is filed there; their verdict is the job summary and the
red check.

Review sync is best-effort: throttled and 5xx responses are retried with
backoff, and an API failure that remains is logged and never fails the gate,
so a review that could not be filed means nothing blocks the merge (the red
check still shows). It files as `github-actions[bot]` with `GITHUB_TOKEN` —
nothing reacts to the review as an event, so no App identity (and therefore no
Vault secret) is needed. The "passed" note is written only after a successful
dismissal, so a still-blocking review never reads "passed". Skipped on fork PRs
(see [Fork pull requests](#fork-pull-requests)) and on PRs authored by
`github-actions[bot]` itself, which GitHub does not let it review.

### `no-issue` label

The gate also syncs a single label, `no-issue` (`src/labels`), mirroring the
**PR-issue-link check only** — a title-only failure never touches it:

- link check **fails** and the label is absent → add it.
- link check **passes** and the label is present → remove it.
- otherwise → no-op.

This is informational, not the enforcement mechanism: it runs regardless of
`enforce`. Label sync is best-effort like the review;
a sync failure never fails the gate. Skipped on fork PRs; see
[Fork pull requests](#fork-pull-requests).

The label already exists in this repo. If it is ever deleted, the next add
recreates it and retries, so an accidental deletion degrades to a self-heal
instead of a failing sync. The constants in `src/labels/index.ts` therefore
mirror the live label (colour `ededed`) — otherwise a delete-then-heal cycle
would silently reskin it.

The label is a projection for humans (PR-list filtering and search), not a
signal to build on: it is skipped on fork PRs and anyone can add or remove it by
hand. The generator (#57713) must read the ticked opt-out checkbox and the
shared bot-exemption sets in `src/`, never this label.

## Architecture — pure core + injected IO

```
ParsedRef  ──►  ResolvedRef  ──►  PolicyDecision
(parser)       (resolver)        (policy)
 pure, no IO    the one API call  pure, no IO
```

- `src/parser` and `src/policy` are pure functions — fully unit-tested, no
  network (see `test/`).
- `src/resolver` is the only part that touches the network (one `fetch` to the
  issues API), behind the `Resolver` interface in `src/types.ts`, so the core
  stays testable without mocking everything.
- `src/gha.ts` is a ~40-line shim of the GitHub Actions calls we use, so the
  action ships with **zero runtime dependencies** — the committed bundle is
  entirely our own code.

|      File       |                                          Role                                           |
|-----------------|-----------------------------------------------------------------------------------------|
| `src/types.ts`  | The `ParsedRef → ResolvedRef → PolicyDecision` contract + `Resolver` interface          |
| `src/parser/`   | Pure section-scoped reference extraction (shared with the generator)                    |
| `src/resolver/` | GitHub-API adapter (issue vs PR vs missing, cross-repo, backport-hop PR fetch)          |
| `src/policy/`   | Pure PASS/FAIL decision from resolved refs + opt-out state                              |
| `src/title/`    | Pure title lint (commitlint active rules) + bot-author exemption                        |
| `src/gate/`     | Orchestrates link (+ backport hop) + title into one `GateOutcome`                       |
| `src/review/`   | Blocking-review render + idempotent sync (pure logic + `fetch` adapter)                 |
| `src/labels/`   | `no-issue` label sync, mirroring the PR-issue-link check (pure logic + `fetch` adapter) |
| `src/gha.ts`    | Minimal `@actions/core` replacement                                                     |
| `src/lint.ts`   | The gate entrypoint                                                                     |

## Security model

The gate is one workflow, `release-notes-pr-gate.yml`, on plain **`pull_request`**
(`opened, edited, synchronize, reopened`; base `main` and `stable/**`).
`pull_request_target` is **not** used and cannot be — it is denied repo-wide by
`.github/conftest-gha-best-practices.rego`.

- **Metadata-only.** The action reads the PR through the API and never checks out
  or executes PR code.
- **Merge queue.** On `merge_group` the whole job is skipped, which a required
  check counts as passing: a required check must report there, and the verdict
  was already given on the PR. Nothing runs in the queue, so no checkout or
  Vault failure can eject a PR.
- **No privileged token.** `GITHUB_TOKEN` only, with `pull-requests: write` (the
  review and label) and `issues: write` (recreating a deleted `no-issue` label).
  No App token, and the gate itself reads no Vault secret. (The workflow's
  observe-build-status step reads Vault for CI health metrics, like every other
  job in the repo; it is `continue-on-error` and plays no part in the verdict.)
- **The check is the job's own conclusion.** GitHub renders it on the PR
  natively, so the gate publishes nothing itself — and it works on fork PRs
  without any token.
- **Accepted trade-off:** on `pull_request` the workflow and this action resolve
  from the PR head, so a PR can edit the code that judges it. That is the same
  trust model as every other lint in `ci.yml` (actionlint, spotless, commitlint),
  and it is accepted with the check **required** too: engineers are trusted, and
  a tampering diff still needs one approving review. CODEOWNERS is advisory
  here — the branch rulesets do not require code-owner review.

### Fork pull requests

GitHub gives a fork PR a **read-only** `GITHUB_TOKEN` and withholds secrets, no
matter what `permissions:` asks for. The workflow therefore passes
`can-write: false` for forks (derived from
`github.event.pull_request.head.repo.full_name == github.repository`), and:

|                          Capability                          | Internal PR |  Fork PR  |
|--------------------------------------------------------------|-------------|-----------|
| Parse the body/title, resolve refs, backport hop (API reads) | ✅           | ✅         |
| Job summary + job log                                        | ✅           | ✅         |
| Red/green check row on the PR (the job's conclusion)         | ✅           | ✅         |
| Blocking review                                              | ✅           | ❌ skipped |
| `no-issue` label                                             | ✅           | ❌ skipped |

So a fork PR is **fully evaluated** and its verdict is fully visible — only the
two writes are skipped, and the job log says so explicitly rather than surfacing
a 403. This is a hard GitHub limitation, not a gap in the action: posting to a
fork PR requires a privileged token, which is precisely what must not be exposed
to PR-head code.

## Build & test

Node 24. The `dist/` bundle is **committed** (Actions runs it directly, no
runtime install) and kept fresh by CI (`release-notes-action-ci.yml` rebuilds
and diffs it).

```bash
npm ci
npm test        # parser + policy unit tests (node --test via tsx)
npm run typecheck
npm run build   # ncc -> lint/dist, generate/dist, apply/dist  (commit the result)
```

## Shared constants

`SECTION_HEADING` and `OPT_OUT_PHRASE` in `src/parser/index.ts` are the single
source of truth for the PR template wording. CI greps the template for
`OPT_OUT_PHRASE`, so the parser and `.github/pull_request_template.md` cannot
drift apart.
