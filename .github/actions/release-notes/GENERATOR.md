# release-notes generator

The `generate` entrypoint of this action builds a release's changelog from **the pull requests that
actually shipped in it**, grouped under the issues they delivered.

It replaces `zcl`, which built the changelog by labelling issues and then listing everything carrying
the label. That model answers "which issues were closed around this time"; this one answers "what
shipped in this range". The difference matters most where the two disagree, and
[Divergences from zcl](#divergences-from-zcl) is where those are enumerated.

**Read this first if:** a release job failed, a release's notes are missing something, or a release's
notes contain something that should not be there. Jump to
[Troubleshooting](#troubleshooting-by-symptom) — every error string the action can emit is listed
there with the file that produced it.

The PR-gate (`lint` entrypoint) is a different thing living in the same package; see
[README.md](README.md). They share the reference parser and the resolver, nothing else.

---

## Contents

- [What it produces](#what-it-produces)
- [How it runs in the release workflow](#how-it-runs-in-the-release-workflow)
- [Reading a run's log](#reading-a-runs-log)
- [The pipeline](#the-pipeline)
  - [1. Baseline and range](#1-baseline-and-range)
  - [2. Commits to pull requests](#2-commits-to-pull-requests)
  - [3. Attribution — which issue does this pull request deliver?](#3-attribution--which-issue-does-this-pull-request-deliver)
  - [4. Categorization — which section does it go in?](#4-categorization--which-section-does-it-go-in)
  - [5. The delivery claim — released, or partially delivered?](#5-the-delivery-claim--released-or-partially-delivered)
  - [6. Render](#6-render)
- [Edge cases](#edge-cases)
- [Troubleshooting by symptom](#troubleshooting-by-symptom)
- [Divergences from zcl](#divergences-from-zcl)
- [The apply dry run](#the-apply-dry-run)
- [Known limits](#known-limits)
- [Running it locally](#running-it-locally)
- [File map](#file-map)

---

## What it produces

Inputs and outputs are declared in [`generate/action.yml`](generate/action.yml). The action is
**read-only**: it writes files and one step output, and never labels an issue, comments on one, or
touches the release. The release workflow publishes what it writes and applies the labels in separate
jobs (see [How it runs in the release workflow](#how-it-runs-in-the-release-workflow)).

| Written to `output-dir`  |                                                                                                                                                                                                                         Contents                                                                                                                                                                                                                         |
|--------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `CHANGELOG-<version>.md` | The full asset. Every shipped pull request, including the internal-only `Maintenance` section and the unattributed bucket. This is the file attached to the GitHub release.                                                                                                                                                                                                                                                                              |
| `release-body.md`        | The release description, the same text as the `customer-body` step output. Written as a file too because the output can be too large to pass through an environment variable.                                                                                                                                                                                                                                                                            |
| `changelog.json`         | One record per pull request: number, title, section, visibility, component, breaking, `issueNumbers`, `closesIssueNumbers`, `attributionSource`. The machine-readable form of the same run.                                                                                                                                                                                                                                                              |
| `labels.json`            | Flat lists of every issue number and pull request number in the release — what the `apply` action labels.                                                                                                                                                                                                                                                                                                                                                |
| `audit.json`             | Two lists. `overrides`: the `allow-unattributed` exceptions actually applied, one row per pull request with its reason — empty when nothing was overridden, and empty when the guard FAILED, since a failed run overrode nothing. `warnings`: every audit line the run produced, in walk order — range anomalies, ruleset bypasses, truncated fields, attribution and categorization reasons, post-gate anomalies. Always present, empty on a clean run. |
| `comments.json`          | **One entry per issue**, naming every pull request that delivered it, with the comment text and a stable marker so a re-run updates rather than duplicates.                                                                                                                                                                                                                                                                                              |

|   Step output   |                                                                            Contents                                                                             |
|-----------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `customer-body` | The release description: everything in the full asset, or — if that exceeds GitHub's 125,000-character limit — a truncated version with a warning banner (§ 6). |

Both outputs are also written to the job's step summary, so a reviewer can see the customer body and
the full asset side by side without downloading anything.

Every JSON output carries `schemaVersion` (currently `2.0.0`), so a consumer cannot silently misread
a shape it was not built for. The `2.0.0` bump is `comments.json` moving from one row per
(issue, pull request) pair to one row per issue: the marker is keyed on the issue, so the old shape
emitted several rows sharing one marker and publishing them would have left only the last — 380
comments on 8.9.0, 123 on 8.10.0-alpha5.

---

## How it runs in the release workflow

The jobs are in `.github/workflows/camunda-platform-release.yml`. The `release-notes-mode` job
decides once per run which path a release takes.

### 8.10 patch releases: live

For a real 8.10 patch release (`8.10.N` with N ≥ 1, neither `dryRun` nor `releaseProcessDryRun`)
whose release branch carries the cutover backport, the generator replaces zcl (#57714). zcl does
not run at all, and there is no zcl fallback within the run. `release-notes-mode` checks the backport
with a sparse checkout of the release branch: the label writer (`src/apply/writer.ts`) must exist,
and the committed generate bundle (`generate/dist/index.js`, the code the action runs) must write
`release-body.md`. Its job summary states the path taken and why, for example "zcl (release branch
lacks the cutover backport (no label writer))".

- **`release-notes`** runs the generator with a read-only token, beside the Docker jobs, and uploads
  its output directory as the `release-notes-<version>` artifact. It passes
  `allow-unattributed: 'true'` with the reason `cutover: 8.10 patch releases (#57714)`.
- **`github`** creates the release as before, but takes `release-body.md` as the body and attaches
  `CHANGELOG-<version>.md` as the asset, instead of running zcl.
- **`release-labels`** adds `version:<version>` to the release's issues and delivering pull
  requests with the [real apply](#real-label-writes). It writes with `GITHUB_TOKEN`, as zcl did,
  which the job scopes to issue and pull request writes only. Label events made with
  `GITHUB_TOKEN` start no other workflows; with an App token every label would start
  `assign-urgency-to-issue.yml`, which runs on any `labeled` event, and the release App token
  carries far broader scopes than labelling needs. The App token comes back with the comments
  (slice 2), which must start downstream automation. "Released in" comments are not posted here;
  the weekly `add-release-comments-to-issues.yml` workflow keeps posting them. It needs only the
  generated notes: the version exists once `release` succeeded (Maven artifacts are published), so
  the labels are applied as soon as the notes exist, even if a later job (docker, `github`) fails.
  This is deliberate, so labelling is never lost to an unrelated failure; zcl, by contrast, ran
  inside `github`, after the docker jobs.

**Rollout.** These jobs run the `generate` and `apply` actions from the release branch checkout, so
the backport order does not matter for correctness: a `release-8.10.N` branch cut before the
backport to `stable/8.10` lacks both pieces and simply stays on zcl, changelog, labels and shadow
run included. The first 8.10 patch branch cut after the backport takes the generator path.

**Neither job can fail the release.** Both carry `continue-on-error`.

- When the generator fails, `github` still creates the release, with a "changelog pending" body and
  no `CHANGELOG-<version>.md` asset, and `release-labels` is skipped, so the `version:<version>`
  labels are **not** applied either. A warning and the job summary say so, and the Slack success
  message carries the manual follow-up, the same alert a failed body update raises. To recover,
  generate the notes [locally](#running-it-locally), set the body from `release-body.md`, attach
  `CHANGELOG-<version>.md`, and run the [Release notes labels](#re-applying-the-labels) workflow for
  the version to apply the labels.
- When the notes were generated but `github` could not download the `release-notes-<version>`
  artifact, the release is pending the same way, but the messages say so: attach `release-body.md`
  and `CHANGELOG-<version>.md` from that artifact by hand. `release-labels` downloads the artifact
  on its own and still runs.
- When the download succeeded but `CHANGELOG-<version>.md` is missing or empty, or
  `release-body.md` is missing, the generator gave nothing usable, and the messages say so. The
  notes were uploaded, so `release-labels` ran on them, and only its own outcome decides whether a
  label line is added.
- When the body update fails although the notes were downloaded, the follow-up and the `github`
  job summary say to set the body from `release-body.md` in the `release-notes-<version>`
  artifact, not from `CHANGELOG-<version>.md`, which is the full asset with the internal sections.
- When labelling fails, in part or in full, a warning says so and the job summary lists every item
  not labelled (the first 100, linked, with the error; `apply-result.json` has all of them). Both
  Slack messages, success and failure, get a line saying the labels were not (fully) applied, with
  the count and a link to the [Release notes labels](#re-applying-the-labels) workflow. Once the notes
  exist, the labels count as missing unless `release-labels` reported success: crashed, timed out
  and failed all get the line. When the changelog line already says the labels are missing, there
  is no second line.
- Both Slack messages carry these follow-ups, from one script
  (`.github/scripts/release-notes-follow-up.sh`): the success message, and the generic failure
  message when another job such as `snyk` or `fossa-release` failed, or `github` itself. The
  generator case is based on the `release-notes` job (it ran and produced no notes), since `github`
  may not have run to the end. Only a successful `github` job counts as "the release exists": the
  re-run advice and the "pending body" wording appear only then; otherwise the line says what to do
  once the release exists. The `github` job's own warning and "Changelog missing" summary follow the
  same rule: they come from its last step, "Report pending changelog", which checks whether "Create
  Github release" succeeded. When `release` itself failed, no release-notes line is added
  at all: the generic failure alert covers it, and the release is redone. Neither job's firing
  depends on the release-notes jobs; on 8.10 patches they now also wait for `release-notes` and
  `release-labels` to finish. If the compose step itself fails, the success message falls back to
  the pre-cutover rule and text (the body-update line on a failed body update), and the failure
  message adds no line.
- **Re-run only an unrelated failed job, with "Re-run job" on that job** (for example FOSSA or
  snyk). "Re-run all jobs" would re-run `release-notes` and `github`, whose "Create Github release"
  step then fails on the existing release and sends a false release-failure alert. Fix the changelog
  and labels as above instead.

The shadow run below is skipped for these releases. Widening the cutover to more versions means
relaxing the version test in `release-notes-mode`.

### Re-applying the labels

Support finds what shipped in a release by its `version:<version>` label, so a release whose
labelling failed, or never ran, must be fixable without re-running the release. The
`release-notes-labels.yml` workflow ("Release notes labels", `workflow_dispatch`) does that: give it
the released version, and optionally the release branch the release workflow used (default
`release-<version>`, the release workflow's own default; the generator uses it only to name the
line branches, `stable/X.Y` and `main`).

- It checks out the release **tag**, which exists for every release, survives the deletion of the
  `release-*` branch, and carries the action code the release ran.
- A read-only job regenerates the notes from the tag, with the same inputs as the release workflow,
  and uploads them as the `release-notes-<version>` artifact.
- A second job, with `GITHUB_TOKEN` scoped to issue and pull request writes, runs the
  [real apply](#real-label-writes) on that `labels.json` and uploads `apply-result.json`. It is not
  `continue-on-error`: an item left unlabelled turns the run red, and the job summary lists it.
- It is idempotent: items that already carry the label are skipped, so it is safe to run any number
  of times. It never edits the release, posts comments or notifies Slack.
- It accepts 8.10 patch versions only (`8.10.N`, N ≥ 1). Other release lines are still labelled by
  zcl, with different semantics, so it refuses them. An 8.10 tag without the cutover backport is
  refused too, by the same test `release-notes-mode` applies (label writer present, generate bundle
  writes `release-body.md`): that release ran on zcl, which labelled it.

### Every other release: shadow mode

Every other version runs the generator in **shadow mode**: beside the legacy `zcl` changelog, never
instead of it. The job is `release-notes-shadow`.

**It cannot break a release.** Four independent reasons, so that no single one has to hold:

- **Nothing depends on it.** It appears in no other job's `needs`, and neither Slack notification
  job looks at its result.
- **It cannot write.** Its own job, with only `contents: read`, `issues: read`, `pull-requests:
  read`. Token permissions are job-scoped, so this is enforced at the boundary, not just promised by
  the code.
- **Failure is absorbed twice.** `continue-on-error` on the step keeps a failing generator from
  failing the job; `continue-on-error` on the job keeps a failing job — dead checkout, hit timeout —
  from turning the release run red.
- **It touches nothing shared.** Separate job, separate runner, separate filesystem. It writes only
  into its own workspace, never near `changelog.md` or `release-artifacts/`.

**It runs after the `github` job, not beside it.** Both call the API with the same `GITHUB_TOKEN`,
and GitHub's secondary rate limit fires on *concurrency* rather than volume, so running in parallel
could throttle zcl's calls and fail the real changelog. Serialising costs only wall-clock time on a
job nothing waits for.

**Kill switch.** Set the repository variable **`RELEASE_NOTES_SHADOW_DISABLED`** to `true` to turn
the job off — no code change, no merge, effective on the next release. Unset means enabled, so
nothing has to be configured for it to work in the first place.

**Scope: patches and alphas, for now.** Minors are skipped — a minor walks thousands of commits and
predates the PR-issue gate, making it both the slowest run and the noisiest comparison. Candidates
(`-rcN`) are skipped too: both tools chain `rcN` to `rc(N-1)`, so the interesting divergence is in
the releases themselves. Widening the scope means relaxing the version test in the job's `if:`.

**Both dry-run flags are skipped**, for the same underlying reason — the tag the generator is asked
to walk to does not exist in this job's fresh checkout:

- `dryRun` sets `-DremoteTagging=false`, so the tag is created only in the release job's own
  workspace and never pushed.
- `releaseProcessDryRun` *does* push a tag, but names it `dryrun-<version>` while `releaseVersion`
  stays plain. The plain tag is therefore still absent — or, worse, resolves to the **previous real
  release** of that version, and the run silently reports the wrong range.

Giving dry runs real coverage needs a separate input naming a ref that actually exists, which is a
change to what the action accepts rather than a condition tweak.

**Timeout is 60 minutes**, generous for a minor's thousands of commits. Because both the step and
the job carry `continue-on-error`, a hit timeout would otherwise vanish with no evidence at all — so
a final `always()` step writes the generator step's `outcome` to the job summary regardless of how
it finished.

---

## Reading a run's log

The run emits a fixed sequence of `info` lines. Knowing them makes a failure locatable before you
read any code.

```
Range <baseline-sha-or-tag>..<target>: <N> first-parent commits.
Mapped <N> commits from their own subject; <M> need the commit-to-PR query.
Prefetched <N> of <M> backport originals in <K> requests.
Pre-classified <N> distinct references in <M> requests.
Read labels and the close event of <N> of <M> referenced issue(s).
Generated release notes for <version>: <N> attributed PR(s).
```

|                    Line                     |                                                                                                                                                      What it tells you                                                                                                                                                      |
|---------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Range ...`                                 | The baseline was resolved and git walked it. A wrong range is visible **here** — check it before reading anything else.                                                                                                                                                                                                     |
| `Mapped ... from their own subject`         | How many commits carried their pull request number in the merge subject (the fast path) versus how many needed the expensive `associatedPullRequests` query. On a healthy squash-merge repo the second number is small: 32 of 3,694 on 8.9.0.                                                                               |
| `Prefetched ... backport originals`         | Every backport marker's original pull request, fetched in one batched pass so the backport hop costs no request of its own. `N < M` means some originals are not merged pull requests; those are fetched over REST, one call each.                                                                                          |
| `Pre-classified ...`                        | Every same-repo reference — bare `#N` or a full `github.com/<owner>/<repo>/...` URL — in every pull request body and every backport original, plus every `closingIssuesReferences` issue, classified in one batched pass.                                                                                                   |
| `Read labels and the close event of N of M` | `M` is every issue attribution produced; `N` how many resolved. `M - N` are references to deleted or transferred issues, which is normal. Every attributed issue is asked about, including ones a backport hop already settled — the delivery rule does not need those, but the `kind/*` visibility rule needs all of them. |
| `Generated release notes ...`               | Success. Files are on disk.                                                                                                                                                                                                                                                                                                 |

Everything else is a `::warning::`. Warnings are **collected and emitted in walk order**, not as
they occur, so the audit log reads the same on every run of the same release. They are also flushed
if the run dies partway — a failed run's diagnostics are the ones most worth reading.

---

## The pipeline

```
|          git            |        GraphQL        |     GraphQL     |  REST + GraphQL
|                         |                       |                 |
| 1. baseline +           | 2. commits to pull    | PR metadata     | 3. attribution
|    first-parent walk    |    requests           |                 | 4. categorization
'-------------------------'-----------------------'-----------------'--------+---------
                                                                              |
   outputs  <---  6. render  <---  5. delivery claim (issue close events)  <---'
```

Each numbered stage is a module with its own tests, and the pure ones (`range`, `attribution`,
`categorize`, `delivery`, `render`) take facts as arguments and do no IO at all, so every branch in
them is reachable from a unit test without a network.

### 1. Baseline and range

**Files:** [`src/range/index.ts`](src/range/index.ts) (pure), [`src/range/walk.ts`](src/range/walk.ts) (the only place that shells out to git).

The baseline is computed **from the version string alone** — no tag list is consulted, every case is
arithmetic on the version number.

|              Target shape               |                          Baseline                           | Resolved by |
|-----------------------------------------|-------------------------------------------------------------|-------------|
| `X.Y.Z` where `Z > 0` (patch)           | tag `X.Y.(Z-1)`                                             | direct      |
| `X.Y.0` (minor)                         | `git merge-base X.Y.0 X.(Y-1).0`                            | fork point  |
| `X.Y.0-alpha1` (first alpha of a cycle) | `git merge-base <target> origin/stable/X.(Y-1)`             | fork point  |
| `X.Y.0-alphaN` where `N > 1`            | tag `X.Y.0-alpha(N-1)`                                      | direct      |
| `<version>-rcM` where `M > 1`           | tag `<version>-rc(M-1)`                                     | direct      |
| `<version>-rc1`                         | whatever `<version>` itself resolves to, per the rows above | see below   |

**Candidates chain.** `8.9.0-rc4` is diffed against `8.9.0-rc3`, `8.10.0-alpha5-rc2` against
`8.10.0-alpha5-rc1`. Each candidate is cut as its own GitHub release and carries the delta since the
one before it; the final untagged version then resolves normally and carries the whole release.
Resolving every candidate against the underlying version instead would republish rc1's entire
changelog under rc2, rc3 and rc4.

The chain terminates at **`rc1`, which has no previous candidate** and so falls through to the
version it stands for: `8.9.0-rc1` resolves `8.9.0`'s baseline, `8.10.0-alpha3-rc1` resolves
`8.10.0-alpha3`'s. Chaining happens **within one alpha**, never across them —
`8.10.0-alpha3-rc2 → 8.10.0-alpha3-rc1`, never back to alpha2's last candidate.

The version a candidate stands for is validated first, so `8.10.1-alpha1-rc2` is rejected for the
same reason `8.10.1-alpha1` is. Only the baseline is computed from the stripped string — the walk,
the labelling and the output filename all keep the real `-rcN` tag.

The walk is `git log <baseline>..<target> --first-parent`. First-parent only: the merge commit of a
pull request is on the line, the commits inside its branch are not, so each pull request appears
exactly once regardless of how many commits it contained.

Rejected at this stage, each with a named error rather than a wrong range:

- `-alpha0` — alphas are 1-based; an alpha0 would compute a baseline of `-alpha-1`, a ref that cannot exist.
- an alpha with a non-zero patch (`8.10.1-alpha1`) — an alpha is a pre-release of a minor, so it
  always carries patch 0. Without this guard it resolved to `8.10.1`, the target's own base version,
  which **can be a real tag** — so the run would have succeeded over a silently wrong range.
- minor `0` (`9.0.0`, `9.0.0-alpha1`) — the baseline for the first minor of a major is the previous
  major's last minor, which no arithmetic on the version string can name. Deliberately rejected until
  a 9.0 release is actually planned.
- dotted alphas (`8.8.0-alpha4.1`), uppercase `-RC1`, bare `-rc`, `-optimize`, `8.10.99-test` — shapes
  the release process no longer cuts. Closed, not oversights; do not widen the regex on the strength
  of old tags.

### 2. Commits to pull requests

**Files:** [`src/range/index.ts`](src/range/index.ts) (`resolveCommitsToPrs`), [`src/resolve/index.ts`](src/resolve/index.ts) (GraphQL).

GitHub writes the pull request number into the subject of the commit it squashes (`... (#61728)`), so
for nearly every commit the mapping is already in hand. That candidate is **derived, never trusted**:
it is confirmed against the pull request's own `mergeCommit`, which must *be* this commit. It is also
looked up *tolerantly* — the number in a subject can be an issue, or typed by hand, and a strict
lookup would abort the whole release on one such commit instead of letting it fall through. Anything
unconfirmed — no number in the subject, unknown pull request, no merge commit, or a merge commit that
is some other commit — falls back to `associatedPullRequests` (filtered to `MERGED`, paginated), so a
wrong guess cannot become a wrong attribution.

Four rules then decide what ships:

1. **A pull request ships only if its own merge commit is one of the walked commits.** Commits pushed
   straight onto a release branch — the release plugin's version bumps, and the reverts that repair an
   orphaned tag — have no pull request of their own, so GitHub credits them to whichever pull request
   later swept that branch into stable. That is the *next* release's merge-back. Without this check,
   8.9.19's notes listed a pull request merged three days after the tag was cut.
2. **Release merge-backs are excluded.** A pull request whose head branch is `release-<version>` and
   whose base is `stable/*` or `main` merges a release branch back into the line it was cut from; it
   delivers nothing of its own. The pattern is anchored on the version (`^release-\d+\.\d+\.\d+`) —
   a bare `release-` prefix also matched a feature branch called `release-notes-gate`, which would
   have dropped real delivered work.
3. **Commits with no pull request at all** are a *ruleset-bypass anomaly* and are warned about, unless
   the message matches the automation whitelist: `[maven-release-plugin]` and
   `Revert "[maven-release-plugin]`. A release job that redoes its version bumps reverts them first,
   so those reverts are as much release automation as the commits they undo.
4. **Ambiguity is never guessed.** A commit associated with several shipped pull requests prefers the
   one targeting the release **line**; still tied, it is warned about and skipped. The line is not
   the `release-branch` input as given: the release workflow passes its temporary `release-X.Y.Z`
   branch, which nothing ever merges into, so a literal match would never pick a winner and every
   ambiguous commit would be skipped. A version-shaped `release-X.Y.Z` is normalized to
   `stable/X.Y` **or** `main` — a patch and a post-branch alpha ship from the first, a pre-branch
   alpha from the second, and accepting both only narrows an ambiguity that would otherwise be
   abandoned. Any other value is matched literally.

A `MERGED` pull request that GitHub reports with **no merge commit** is a data anomaly. It is **kept**,
with a warning saying its range membership is unverified — under-inclusion is the failure this work
exists to fix.

These three exclusion outcomes are deliberately reported as three different sentences, not one. A
merge-back is excluded *even though* it merged here; an out-of-range pull request is excluded
*precisely because* it did not; a commit with no pull request is a possible ruleset bypass. Collapsing
them produces an audit line that is flatly untrue.

### 3. Attribution — which issue does this pull request deliver?

**Files:** [`src/attribution/index.ts`](src/attribution/index.ts) (pure chain), [`src/pipeline/index.ts`](src/pipeline/index.ts) (composition, backport hop), [`src/parser/index.ts`](src/parser/index.ts) (reference parsing, shared with the gate).

The chain runs **unconditionally in this order** and terminates at the first step that decides:

| Step |    `attributionSource`    |                                                                                                                                           Meaning                                                                                                                                           |
|------|---------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1    | `optOut`                  | The `Related issues` opt-out checkbox is ticked — an author's deliberate declaration. No issues.                                                                                                                                                                                            |
| 2    | `section`                 | Eligible references in the `## Related issues` section resolve to at least one live issue.                                                                                                                                                                                                  |
| 2′   | `resolutionFailed`        | The section *had* eligible references, at least one **dead** (deleted/unknown number), and none resolved to a live issue. A real problem: the link exists, its target is gone. A section ref that resolves to a **pull request** rather than a dead number does not fail here — see step 3. |
| 3    | `closingIssuesReferences` | GitHub's own native closing-reference field is non-empty. Also reached when the section's only references point at a pull request rather than an issue — GitHub itself may still know the closing issue.                                                                                    |
| 4    | `legacyBodyScan`          | A **keyworded** reference (`closes`/`fixes`/`resolves`/`completes`/`relates to`/`related to #N`) found in the body, outside the section. A bare `#N` never counts. Skipped for dependency bots (see below).                                                                                 |
| 5    | `unattributed`            | Nothing found anywhere. A real problem: no link at all.                                                                                                                                                                                                                                     |
| —    | `botExempt`               | Applied **last**, only over `unattributed`/`resolutionFailed`, for authors in `BOT_LINK_EXEMPT` (currently `renovate[bot]`). An exempt bot that *did* link a real issue keeps that attribution.                                                                                             |

Parsing rules that catch people out:

- **HTML comments are stripped before anything is parsed.** The PR template's own instructional
  `<!-- ... closes #1234 ... -->` block lives inside `## Related issues` and is invisible in the
  rendered body, so a pull request that left the boilerplate untouched must not be attributed to
  whatever issue the comment names.
- **Cross-repo references never attribute.** Parsed references such as `camunda/other#7` are recorded
  and reported, never used. Native `closingIssuesReferences` are filtered by repository identity
  before any local issue lookup, including references to private repositories. A foreign issue
  number never becomes a same-numbered local issue. Without a valid local reference, the normal
  opt-out, bot-exemption, or unattributed handling applies.
- **A `Backport of #N` marker is a delivery-hop signal, not an attribution reference.** It counts
  however it is phrased (`⤵️ Backport of #N`, `Manual backport of <url>`, `This is a manual
  backport of #N`), except in prose about a backport: right after `the` (`the backport of #N`,
  `the 8.8 backport of #N`) or a negation (`not a`, `isn't a`). That prose is a bare `#N`. The
  accepted cost: a manual backport whose only marker reads `This PR is the 8.10 backport of #N`
  loses its hop and fails the gate as unlinked; write `Backport of #N` instead.
- At most **20** references per pull request are resolved (`MAX_REFS`), prioritised so closing
  references survive the cap ahead of merely informational ones, and at most **5** in flight
  (`CONCURRENCY`). This is a defence against a body engineered to fan out into hundreds of API calls.
- The legacy body-wide scan only runs when the earlier steps cannot terminate. Since the body
  *contains* the section, running it unconditionally resolved every section reference a second time.
- **Dependency-bot bodies are never body-scanned.** A `deps` author in `BOT_CATEGORY_OVERRIDES`
  (`renovate[bot]`, `dependabot[bot]`) embeds the upstream changelog, whose `Fixes #N` point at the
  upstream repo. For a backport, the original's author decides.

**The backport hop.** If a backport marker is present, the decision is taken from **the original pull
request's body**, not the backport's. The hop fires whenever the marker is present, not only when the
backport's own body yielded nothing: `backport-action` copies the original's references into
`relates to ...` *without stripping HTML comments*, so the template's own example references arrive as
visible, author-looking references. A body-wide scan of that *succeeds* — which is exactly why gating
the hop on failure once let a 2018 issue title describe a 2026 fix. An explicit opt-out tick on the
backport is the one thing that outranks the original: unlike a copied reference, it is a deliberate
statement about this pull request.

The backport's own **closing** references (`closes`/`fixes`/`resolves`/`completes`) are added on top
of the original's issues: a human adds one to a backport for a branch-specific issue, and
`backport-action` never writes one. Its `relates to`, bare `#N` and cross-repo references stay
ignored — that is where the copied references land. As for a direct pull request, a backport with a
`## Related issues` section counts only the closing references inside it; without one, its whole
body is read. If the original yields no issue but the backport closes one, the backport's own
references decide, read as `section` when they sit in its `## Related issues` section and
`legacyBodyScan` otherwise. Either way the delivery path stays `backportHop`. A dead closing
reference on the backport is never used, and is reported exactly as for a direct pull request. A
backport that links an issue only through `relates to` is not attributed to it. The PR-gate does not
read the backport's own body: when the original links no issue, a backport passes the gate only if
its `closes #N` sits under its own `## Related issues`.

**The post-gate anomaly.** When `gate-required-at` is set, a pull request merged after that watermark
should have terminated at the section step by construction. Reaching `closingIssuesReferences` or
`legacyBodyScan` instead means the section contract was not observed, and the run warns
`post_gate_fallback_attribution`. For a backport hop the timestamp compared is **the original's** — a
post-gate backport of a pre-gate original is not a gate violation — unless the backport's own
closing references decided, in which case it is the backport's. This affects the warning only,
never the attribution.

### 4. Categorization — which section does it go in?

**File:** [`src/categorize/index.ts`](src/categorize/index.ts) (pure).

The conventional-commit type in the title maps to a section:

|                     Type                      |            Section             |                       Visibility                        |
|-----------------------------------------------|--------------------------------|---------------------------------------------------------|
| `feat`                                        | Features                       | customer                                                |
| `fix`                                         | Bug Fixes                      | customer                                                |
| `perf`                                        | Performance                    | customer                                                |
| `docs`                                        | Documentation                  | customer                                                |
| `deps`                                        | Dependency updates             | customer (issue-less bumps: full asset only, see below) |
| `revert`                                      | Reverts                        | customer                                                |
| `refactor`, `build`, `ci`, `test`, `style`    | Maintenance                    | **internal** — full asset only                          |
| `merge`                                       | *(excluded from both outputs)* | —                                                       |
| anything else, or a title that does not parse | Uncategorized                  | customer                                                |

An unparseable title is **never dropped** — it lands in `Uncategorized` and produces a warning naming
the title and its author. On a pre-gate range this is loud by design: 8.9.0 produced 665 uncategorized
entries from historical non-conventional titles.

Bot titles that cannot be trusted as the category source are overridden by author:

|                        Author                        |                                         Override                                          |
|------------------------------------------------------|-------------------------------------------------------------------------------------------|
| `backport-action`, `monorepo-devops-automation[bot]` | `inherit-original` — the original pull request's title is substituted before categorizing |
| `renovate[bot]`, `dependabot[bot]`                   | forced to `deps`                                                                          |

An unlisted bot is treated like a human: its title must parse. This is deliberate — `qa-processes[bot]`,
for example, titles everything `test:`/`ci:` already, so a map entry would add nothing but a place to
drift.

For a `deps:` pull request the line is rewritten as `name: old → new`, read from dependabot's title or
from renovate's body table. If neither shape matches, the plain title is kept.

Component comes from component labels: none → `null`, one → that label, several → `Multiple components`
plus a warning naming them. `breaking` comes from the breaking-change label.

**The issue's `kind/*` label overrides visibility.** A section describes the *change*; it says nothing
about who the change is for. A CI gate lands as `feat:`, a flaky-test repair as `fix:`, a load-test
folder marker as `docs:` — and each then reads to a customer as a feature, a bug fix and a
documentation change. The audience is recorded only on the issue, and only there: a delivering pull
request carries no `kind/*` label of its own. So an entry whose linked issues are **all**
`kind/task` or `kind/epic` is forced to `internal` — still listed, but dropped from the release
description before any customer-facing entry if it must be truncated (§ 6), with a warning naming the
label that did it.

Hidden only when *every* linked issue is internal. One pull request routinely closes a customer bug
and a QA task together — 8.9.19's #61857 closed both `kind/bug` #61719 and `kind/task` #56995 — and
hiding on any internal label would suppress the real fix along with the task. A pull request linking
no issue at all is never hidden: absence is not a signal.

The `kind/*` label is read from at most **20** labels per issue (GraphQL's page size); an issue with
more carries `labelsTruncated` and produces a warning, since a `kind/*` label past the cap would
otherwise be kept in a truncated release description with no signal that anything was missed.

`SECTION_BY_TYPE` above is keyed on the same `TITLE_TYPES` tuple the PR-gate lints against
(`src/title/index.ts`), so a new commitlint type is a compile error here until it is routed to a
section — it cannot silently fall through to `Uncategorized`.

Measured on 8.9.19: this removed 3 of 23 customer-facing lines, all internal work — the PR-gate
epic under **Features**, a flaky integration test under **Bug Fixes**, and an *8.10* load-test epic
under **Documentation**.

### 5. The delivery claim — released, or partially delivered?

**File:** [`src/delivery/index.ts`](src/delivery/index.ts) (pure), fed by `fetchIssueFacts` in [`src/resolve/index.ts`](src/resolve/index.ts).

This decides, per issue, whether **this** pull request is the one that delivered it — the difference
between `Released in 8.9.19 (#61871)` and `Partially delivered in 8.9.19 by #61960` in `comments.json`.

The question is asked **of the issue, not of the pull request**. A `closes` keyword is a statement of
intent in a body that can be edited afterwards, and several pull requests delivering one issue each
write one. `ClosedEvent.closer` is what GitHub recorded when the state actually changed: exactly one
pull request can be the closer, and no later body edit moves it.

Three rules, in order:

1. **A backport hop is trusted wholesale.** The backport bot writes no closing keyword, and a merge
   into a stable branch fires no close event at all — GitHub only auto-closes from the **default**
   branch. Both signals are structurally blank for every backport, so trusting the hop is what keeps a
   patch release from reporting its entire contents as partial. This covers the issues a backport
   closes itself too: its merge into a stable branch fires no close event either.
2. **Where GitHub recorded a closer, it decides — both ways.** Naming another pull request is a
   positive statement that this one did *not* close the issue, even if this one's body says it did.
3. **Where it recorded none** — the issue is open, a human clicked Close, or a bare commit closed it —
   fall back to the pull request's declared `closingIssuesReferences`. This is the off-default-branch
   case seen from the other side: a fix merged straight to `stable/8.9` fires no close event, so its
   own keyword is the only signal that exists.

An issue closed as `NOT_PLANNED` or `DUPLICATE` is excluded under **every** rule, backport hop
included: whatever a body claims, GitHub's own record says that issue was abandoned, not shipped.
This check runs before the backport-hop rule, not after it, precisely so the hop cannot bypass it.

**A closer in another repository is not read as one of ours.** `camunda/camunda-docs#4852` genuinely
closes `camunda/camunda#26937`, and its number means nothing in this repository's numbering — read
unguarded it would credit whichever unrelated pull request happens to share it.

The lookup is one batched phase **after** attribution, because the issue set is what attribution
produces. Issues a backport hop already settled are never looked up.

### 6. Render

**File:** [`src/render/index.ts`](src/render/index.ts) (pure — which issues a pull request closed is supplied by the caller, never derived here).

**The unit of presentation is the user-visible change, not the pull request.** Entries are grouped by
the pull request's **first linked issue**; a pull request with no issue (opt-out, bot-exempt,
unattributed) has nothing to group under and stays a single-PR entry.

```
- Add agent history API (#55) — #101, #102, #103, #104
- Fix draining state never written (#61277) — #61874
- Rework the scheduler (#59931) — #61717 (partially delivered)   ← issue still open
- ci: bump the runner image (#60840)          ← no issue: pull request only
```

**An entry whose issue is still open says so.** Grouping puts one line under the
issue's own title, which reads as the whole feature shipping — so an entry whose
issue GitHub still reports as `OPEN` is marked `(partially delivered)`. Keyed on the
issue being open, deliberately *not* on "did a pull request in this range close it":
8.9.19's #55699 is closed as `COMPLETED` with no recorded closer, because a human
clicked Close, and calling that partially delivered would be a false claim about
finished work rather than caution. An issue absent from the lookup is never marked —
absence is not evidence.

**Dependency bumps group by package, not by pull request.** A release that moves one
package five times published five lines a reader had to reconcile by hand, and 8.9.19
shipped two byte-identical `io.github.classgraph: 4.8.193 → 4.8.194` lines from #61527
and #61528. Each package now gets one line spanning where the release started to where
it ended, citing every pull request that moved it:

```
- io.github.classgraph:classgraph: 4.8.193 → 4.8.194 (#61527, #61528)
```

Across pull requests the walk order settles which update came first — newest first, so
the earliest is last. The renderer receives one ordered list before separating attributed
and unattributed pull requests; the full asset preserves their interleaving even when the
unattributed guard is overridden. Within one pull request it cannot: a grouped renovate body lists
rows per lockfile, not in time order, and the positional answer gave
`browserslist: 4.28.2` when the release really started at `4.28.1`. So versions are
compared numerically where they can be, and walk order is the fallback for anything
unorderable — a digest or a short sha, where walk order *is* the chronology. The same
collapse fixes a single renovate pull request listing one package twice, and a pull
request bumping several packages now produces one line each instead of a `;`-joined
run-on.

Where a group's pull requests disagree on section — a `feat`, a `fix` and two `refactor`s delivering
one issue — the **most customer-visible** section wins, ranked by the section order below. Deliberately
*not* "the section of the pull request that closed the issue": that would depend on the closer lookup
and has no answer at all when nothing in the range closed the issue.

Section order (also the output order):

```
Features · Bug Fixes · Performance · Documentation · Dependency updates · Reverts ·
Maintenance · Uncategorized
```

Breaking changes are additionally hoisted into a `## Breaking changes` section at the top.
A grouped dependency entry is breaking if any contributing pull request is marked breaking.
An opt-out pull request is grouped by its title type like any other — having no tracked issue says
nothing about what the change is. In the full asset every `#N` is a link to `https://github.com/<owner>/<repo>/pull/N` (GitHub
redirects it to `/issues/N` for an issue), because that file does not autolink the way a release body
does. The release description keeps bare `#N`, which GitHub autolinks: a URL per reference costs 49
characters, and on 8.10.0 it would more than double the full asset (352,445 to 785,097) and push the
description past the limit.

The two outputs are the same list of changes with one difference: the **release description** (the
`customer-body` output) must fit GitHub's release body limit, the **full asset**
(`CHANGELOG-<version>.md`) has none.

**Everything is shown unless it does not fit.** A GitHub release body is capped at 125,000 characters,
whether set through the API or pasted in the web editor, which silently cuts a longer paste. On 8.10.0
the body would have been 143,151 characters, ~43k of it bot dependency bumps. So the release
description starts as the whole full asset. Only if that is over the limit are categories dropped,
one at a time and in this order, until it fits:

1. dependency updates without a linked issue — replaced by one line saying how many packages were left
   out (`N dependency updates are listed in the full changelog, CHANGELOG-<version>.md.`, "N other …"
   when the section also lists bumps). A bump sharing a package with a breaking bump is kept, so no
   version range is split;
2. `Maintenance`;
3. `Reverts`;
4. changes tracked only by internal issues (`kind/task`, `kind/epic`);
5. changes without an attributed issue (the `unattributed` bucket);
6. `Documentation`.

A breaking change is never dropped. A pull request goes only together with the rest of its entry —
one that shares an issue with a pull request that stays is kept, so a line never loses a `#N` it has
in the full asset. If everything droppable is gone and the body is still too long, entries are cut
from the end, stopping short of the `## Breaking changes` block; should that block alone exceed the
limit, the body stays over it and `audit.json` warns. Whenever anything was dropped or cut, the body starts with

```
> [!WARNING]
> The release notes are truncated, for full list of changes please download the full assets from [here](<asset URL>).
```

where the URL is `https://github.com/<owner>/<repo>/releases/download/<version>/CHANGELOG-<version>.md`.
The banner is counted against the limit, and `audit.json` records what was dropped.

**The unattributed guard.** If any pull request landed in the `unattributed`/`resolutionFailed` bucket,
the job **fails by default**. Every output is still written first — `audit.json`'s whole purpose is
explaining which pull requests and why — and only then does the job fail. Override with
`allow-unattributed: true` **and** a non-empty `unattributed-reason`, which is recorded per pull request
in `audit.json`. The failure message names the two kinds separately, because they need opposite fixes:
`unattributed` needs a link added; `resolutionFailed` already has one and its *target* is gone.

---

## Edge cases

A quick index of everything handled specially, and where.

|                           Case                            |                                 Behaviour                                  |                  File                  |
|-----------------------------------------------------------|----------------------------------------------------------------------------|----------------------------------------|
| Release candidate `rcM`, `M > 1`                          | diffed against `rc(M-1)`, within the same alpha                            | `range/index.ts`                       |
| Release candidate `rc1`                                   | falls through to the version it is a candidate for                         | `range/index.ts`                       |
| `-alpha0`                                                 | rejected as unrecognized                                                   | `range/index.ts`                       |
| Alpha with non-zero patch                                 | rejected with a named error                                                | `range/index.ts`                       |
| First minor of a major (`9.0.0`)                          | rejected — baseline underivable                                            | `range/index.ts`                       |
| Dotted alpha (`8.8.0-alpha4.1`)                           | rejected; closed shape, not a parser gap                                   | `range/index.ts`                       |
| Release merge-back                                        | excluded by branch topology                                                | `range/index.ts`                       |
| Version-bump / orphaned-tag-repair commits                | whitelisted, not reported as bypasses                                      | `range/index.ts`                       |
| Commit with no pull request                               | ruleset-bypass warning                                                     | `range/index.ts`                       |
| Commit with several pull requests                         | prefers the one targeting the release branch; else warns and skips         | `range/index.ts`                       |
| `MERGED` pull request with no merge commit                | kept, membership stated as unverified                                      | `range/index.ts`                       |
| Rebase-merged pull request (no `(#N)` in subject)         | falls back to the `associatedPullRequests` query — about 19 per minor      | `generate.ts`                          |
| PR template boilerplate in an untouched body              | HTML comments stripped before parsing                                      | `parser/index.ts`                      |
| Cross-repo reference                                      | recorded, never attributes                                                 | `attribution/index.ts`                 |
| Dead / deleted issue reference                            | `resolutionFailed`, named in the failure message                           | `attribution/index.ts`                 |
| Backport pull request                                     | the **original's** issues, plus the backport's own closing references      | `pipeline/index.ts`                    |
| Opt-out ticked on a backport                              | outranks the original                                                      | `pipeline/index.ts`                    |
| `renovate[bot]` with no link                              | `botExempt`, does not fail the guard                                       | `pipeline/index.ts`, `title/index.ts`  |
| Post-gate fallback attribution                            | warning only, never changes attribution                                    | `attribution/index.ts`                 |
| Unparseable title                                         | `Uncategorized` + warning; never dropped                                   | `categorize/index.ts`                  |
| `merge:` title                                            | excluded from both outputs, and never trips the guard                      | `categorize/index.ts`, `generate.ts`   |
| Several component labels                                  | `Multiple components` + warning                                            | `categorize/index.ts`                  |
| >20 labels or >20 native closing refs on one pull request | truncation warned per field                                                | `resolve/index.ts`                     |
| Issue closed by a human or a bare commit                  | falls back to the declared keyword                                         | `delivery/index.ts`                    |
| Issue closed as `NOT_PLANNED` / `DUPLICATE`               | never reported as delivered                                                | `delivery/index.ts`                    |
| Issue closed from another repository                      | not read as one of ours                                                    | `resolve/index.ts`                     |
| Several pull requests delivering one issue                | one rendered line citing all of them; only the real closer says "Released" | `render/index.ts`, `delivery/index.ts` |
| Nonexistent issue number in a batch                       | tolerated per-alias; the batch survives                                    | `resolve/index.ts`                     |

---

## Troubleshooting by symptom

### The job failed

|                                               Message                                               |                                                             Cause                                                              |                                                                                            What to do                                                                                            |
|-----------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Not a recognized release version: "X"`                                                             | The version does not match `X.Y.Z[-alphaN][-rcM]`.                                                                             | Check the tag. If it is a shape we genuinely cut now, widen `VERSION` in `src/range/index.ts` — and add the case to [Edge cases](#edge-cases).                                                   |
| `Unsupported release version "X": an alpha is a pre-release of a minor, so it must carry patch 0.`  | Something tagged `X.Y.Z-alphaN` with `Z > 0`.                                                                                  | The tag is wrong, not the action. This guard exists because the wrong baseline here *succeeds* silently.                                                                                         |
| `...the baseline for the first minor of a major...cannot be derived from the version number alone.` | A `X.0.0` release.                                                                                                             | Deliberately unsupported. Decide the baseline by hand and extend `resolveBaselineStrategy`.                                                                                                      |
| `Release-notes attribution gate failed for N pull request(s).`                                      | Pull requests with no linked issue, or whose every linked issue is dead.                                                       | The message names both groups separately. Fix the links, or re-run with `allow-unattributed: true` and a reason. All outputs — including `audit.json` — were already written before the failure. |
| `GITHUB_REPOSITORY must be set to "owner/repo", got ""`                                             | Running outside Actions without the variable.                                                                                  | See [Running it locally](#running-it-locally).                                                                                                                                                   |
| `gate-required-at must be a parseable date, got "X"`                                                | Malformed workflow input.                                                                                                      | ISO-8601, or empty.                                                                                                                                                                              |
| `GitHub GraphQL API returned HTTP 401/404`                                                          | Token missing or lacking read scope.                                                                                           | The action needs read-only access to commits, pull requests and issues.                                                                                                                          |
| `GitHub API kept returning HTTP 403 past 5 attempts`                                                | GitHub's **secondary** rate limit, which fires on concurrency rather than volume — the primary quota can still read 5000/5000. | Re-run. If it repeats, lower `WORKERS` in `src/generate.ts` (currently 3); `resolveRefs` already runs up to `CONCURRENCY` per pull request, so the two limits multiply.                          |
| `GitHub GraphQL request kept failing (...) past 5 attempts`                                         | A batch that stayed broken. Commit batches bisect down to a single commit before giving up; a failure at that size is real.    | Read the named cause. A `502` on the commit query is GitHub timing out on query cost — lower `COMMIT_BATCH_SIZE`.                                                                                |
| `Malformed GraphQL response: missing <field>`                                                       | GitHub returned a shape the client did not expect.                                                                             | Not transient — the same request fails identically at any size. The message names the exact field and the commit or pull request it belonged to.                                                 |
| `GitHub GraphQL error: <message>`                                                                   | A non-`NOT_FOUND` field error, e.g. `FORBIDDEN`.                                                                               | Deliberately fatal. Only missing-node errors are tolerated.                                                                                                                                      |

### The job passed, but the notes look wrong

|                         Symptom                         |                                                  Likely cause                                                  |                                                Where to look                                                 |
|---------------------------------------------------------|----------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------|
| Far too many or too few entries                         | Wrong baseline.                                                                                                | The first log line. Compare against [the baseline table](#1-baseline-and-range).                             |
| A pull request from *after* the tag appears             | Should be impossible — the merge-commit membership check exists for exactly this.                              | `resolveCommitsToPrs` in `src/range/index.ts`; check the warning list for `did not merge inside this range`. |
| The previous release's merge-back appears               | The head branch did not match `^release-\d+\.\d+\.\d+`.                                                        | `isReleaseMergeBack` in `src/range/index.ts`.                                                                |
| A delivered change is missing entirely                  | Its commit was warned about — ambiguous, or credited only to out-of-range pull requests.                       | Search the warnings for its commit SHA.                                                                      |
| Everything is in `Uncategorized`                        | Titles predate conventional commits. Expected on old ranges.                                                   | Warning count; `categorize/index.ts`.                                                                        |
| A backport's line shows the wrong issue title           | The hop inherited the original — verify the `Backport of #N` marker points where you think.                    | `pipeline/index.ts`.                                                                                         |
| An issue says "Released" but was not finished           | The closer lookup found no recorded closer and fell back to the declared keyword.                              | `delivery/index.ts` rule 3; check the issue's own close event.                                               |
| An issue that *was* finished says "Partially delivered" | GitHub records a different pull request as the closer — often the original on `main` for work backported here. | `delivery/index.ts` rule 2.                                                                                  |
| One issue produces several near-identical lines         | Its pull requests linked *different* first issues, so they grouped apart.                                      | `entryKeyFor` in `src/render/index.ts`.                                                                      |

### CI on a pull request touching this package

|                                                                    Symptom                                                                     |                                                                                                                                                     Cause                                                                                                                                                     |
|------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Lint / Release-notes action / verify` fails at `Fail if committed dist is stale`, but `npm ci && npm run build` reproduces the bundle locally | The branch is behind `main` and `main` bumped the bundler. CI builds the **merge** of the branch into main, pairing main's `@vercel/ncc` with your branch's bundle. Rebase onto `main`, re-run `npm ci`, rebuild, commit the bundle. A locally reproducible build proves nothing until the branch is current. |

---

## Divergences from zcl

Both tools resolve the **same range endpoints** — verified by running zcl's own
`camunda/infra-global-github-actions/previous-version` resolver against this repository's tags:
`8.10.0-alpha5 → 8.10.0-alpha4`, `8.9.19 → 8.9.18`, `8.9.0 → 8.8.0` (and `git merge-base 8.8.0 8.9.0`
is exactly the fork point this action uses, so those two are the same commit set).

What differs is everything after that:

|            |                                       zcl                                        |                            this generator                            |
|------------|----------------------------------------------------------------------------------|----------------------------------------------------------------------|
| Unit       | the issue                                                                        | the pull request, grouped under its issue                            |
| Selection  | issues carrying a `version:<tag>` label, applied by a separate `add-labels` pass | pull requests whose merge commit is on the range's first-parent line |
| Traversal  | all parents (14,529 commits on 8.9.0)                                            | first-parent only (3,694)                                            |
| Candidates | `rcN` walks back to `rc(N-1)`                                                    | same — `rcN` walks back to `rc(N-1)`, `rc1` to the version itself    |

Consequences, measured against the shipped assets for four releases:

- **Issues zcl publishes that this does not**: 0 of 10 on 8.9.19, 1 of 237 on 8.10.0-alpha5, 4 of 896
  on 8.9.0. Every one of them was either closed with *no pull request delivering it* — which an
  issue-label scrape publishes and a PR-as-unit generator by definition does not — or closed by a pull
  request that is not on the first-parent line.
- **Entries this publishes that zcl does not**: 204 extra issues on the alpha, 846 on the minor, all
  from pull requests whose range membership is verified against git.
- **Candidate releases agree**: both chain `rcN` to `rc(N-1)`, verified by running zcl's own resolver
  (`8.10.0-alpha5-rc2 → 8.10.0-alpha5-rc1`, `8.9.0-rc2 → 8.9.0-rc1`). Over the real
  `8.10.0-alpha5-rc1..rc2` range (32 commits) the generator carries 4 of zcl's 4 issues and names no
  pull request off the first-parent line.

---

## The apply dry run

The `apply` action (`apply/action.yml`) has two modes. The default, `dry-run=true`, rehearses the
replacement for zcl's labels and the weekly script's comments: it plans the writes a real apply
would make, compares that plan with what zcl labelled, and reports the difference. A dry run
**never writes to GitHub**. `dry-run=false` writes the labels; see
[Real label writes](#real-label-writes) below.

The dry run runs in the shadow job right after the generate step, with the same read-only token.
Its `compared` output is `false` when the comparison was skipped or no issue carried the label, and
the shadow job's closing summary line and a warning annotation say so, so a skipped run does not
read as a clean one. The report artifact is named `apply-divergence-<version>-<run attempt>`, so a
job re-run uploads a fresh one.

**What it compares.** The generator's issue set (`labels.json`) against every issue carrying
`version:<version>`, read in one paginated listing. Issues land in three buckets: both agree,
generator only, zcl only. Pull requests are reported as counts only: zcl labels a small fraction
of them (about 132 of 5,587 on 8.10.0), so a per-PR list would be noise.

**Hints state facts.** For a divergent issue the report quotes the delivering PRs, the relation
kind, each PR's own `attributionSource` and `deliveryPath`, and the issue's state. When the generator
has no entry for the issue, it says so. It does not guess at a cause. Each bucket lists the first 20; `apply-divergence.json` (uploaded as a run artifact) holds
the full plan.

**What it would do.** Labels not already present, and one comment per issue, using the legacy
weekly script's rule: closed issues only, never ones closed as not planned or as a duplicate.
Skipped issues are counted by reason, so the effect of "closed only" is visible. An issue whose
state could not be read is skipped, never commented on.

**Existing comments.** The latest 100 comments of each issue are read (one batched query, which also
gives the issue's state; an issue with more is named in a warning, since the legacy script reads all
of them). An issue the legacy script already commented on for this version
(`This has been released in version [<version>]`) or that already carries the generator's marker is
skipped, so the plan never duplicates a comment. The report also compares the two sets: legacy
commented and the generator agrees, generator would comment and legacy has not, legacy commented
and the generator would not. The legacy script runs weekly, so right after a release the first
count is usually zero; compare again after its next run.

**A dry run must not look green when it compared nothing:**

|                                Situation                                |                                 Result                                 |
|-------------------------------------------------------------------------|------------------------------------------------------------------------|
| Generate step did not succeed                                           | Skipped, warning names the outcome                                     |
| `labels.json` / `comments.json` missing or malformed (shape, `version`) | Skipped, warning names the file                                        |
| `changelog.json` missing or unusable                                    | Compared; hints lose the PR attribution facts                          |
| `dry-run` not exactly `true` or `false`                                 | The step fails                                                         |
| Unknown `schemaVersion` major                                           | Skipped (refused, not guessed at)                                      |
| No issue carries the label                                              | Warning, generator's plan shown, no comparison                         |
| Some issue states unreadable, or comments truncated                     | Warning names them; the report marks the comment comparison incomplete |
| API failure (permission, retries exhausted)                             | The step fails; the job summary and a warning name the apply outcome   |

### Real label writes

With `dry-run=false` the action adds `version:<version>` to every issue and pull request in
`labels.json` that does not carry it yet. It reads who already has the label with the same listing
the dry run uses, so a re-run adds nothing. If that listing cannot be read, a warning in the summary
says so and every item is labelled, which is safe because adding a label an item carries is a no-op.
The summary and `apply-result.json` (`existingLabelsRead: false`) then say that the added count may
include items that already carried it. An empty `labels.json` is reported as a warning, not as
"nothing to add", since a release with no delivered work points at the generate step. Issues and pull requests both go through
`POST /repos/{owner}/{repo}/issues/{number}/labels`. When there is something to add, the label is
created first if the repository lacks it (colour `8e8e8e`, like the labels zcl created); an
"already exists" answer counts as existing, and a failed check is only a warning, because adding a
missing label creates it anyway.

Writes are made one at a time, a second apart, as GitHub asks for content-creating requests. A
secondary rate limit (403 or 429 naming it, or carrying `retry-after`) is waited out and retried by
the shared `fetchWithRetry`. On writes, a named `retry-after` is honoured in full and an unnamed one
waits at least a minute; reads cap a named wait at 60 s and otherwise keep the shorter exponential
backoff. All the waiting of one apply run, on rate limits and transient errors alike, is capped at
**8 minutes in total**: a wait that would pass it is not taken, and that item and every later write
fail as "Not attempted", without sending anything early while GitHub still limits the token. They
are listed like any failed item, so a re-run picks them up, and the summary gives the number of
retries and the total wait. With the 1 s pacing, a patch's tens of items finish well inside a
20-minute job timeout. A bare 403 is a permission failure and is not retried. Writes do not follow redirects: a transferred issue answers with a 3xx,
and a followed redirect would turn the POST into a GET that writes nothing, so a 3xx is a failed item. A failed item is recorded and the rest go on. The job summary gives
the counts (added, already carried it, failed) and lists the first 100 failed items, each linked to
its issue or pull request with its error, then "+N more"; `apply-result.json` (`schemaVersion`
`1.0.0`) records all of them in `input-dir`. The step
fails when any item failed, and its `applied` and `failed` outputs carry the counts.

Unlike the dry run, missing or malformed input files and a generate outcome other than `success`
fail the step: a write that quietly did nothing would read as done.

The release workflow runs it in the `release-labels` job for 8.10 patch releases only, with a
`GITHUB_TOKEN` scoped to issue and pull request writes, and never lets a failure fail the release
(see [8.10 patch releases: live](#810-patch-releases-live)).

**Labels only.** `comments.json` is not acted on in this mode. The weekly
`add-release-comments-to-issues.yml` workflow still posts the "released in" comments.

---

## Known limits

Recorded so they are not mistaken for bugs, and not re-investigated.

- **The delivery claim is a point-in-time snapshot.** It is computed at tag time and published
  immutably. An issue edited, reopened or re-closed afterwards desyncs from the notes. Accepted:
  release notes describe what shipped, and shipping is immutable.
- **The backport-hop exception is structural, not a shortcut.** GitHub only auto-closes issues from
  the default branch, so on every stable-branch release the recorded closer is the original `main`
  pull request, permanently out of range. The closer lookup cannot remove this exception.
- **A pre-gate range needs `allow-unattributed`.** 8.9.0 carries 1,005 pull requests with no linked
  issue, because the PR-gate did not exist yet. This is by design: the guard fails by default and the
  operator states a reason.
- **Major releases are rejected**, pending a real 9.0 plan.
- **Cross-repo references never attribute**, even when they are the only link a pull request has.

---

## Running it locally

Inputs arrive as `INPUT_*` environment variables, and the working directory must be a checkout with
the release tags and the relevant `origin/stable/*` refs present.

```bash
cd <a camunda/camunda checkout>
mkdir -p /tmp/out
env \
  GITHUB_REPOSITORY=camunda/camunda \
  "INPUT_TOKEN=$(gh auth token)" \
  "INPUT_TARGET-VERSION=8.9.19" \
  "INPUT_RELEASE-BRANCH=stable/8.9" \
  INPUT_ALLOW-UNATTRIBUTED=true \
  "INPUT_UNATTRIBUTED-REASON=local validation run" \
  "INPUT_OUTPUT-DIR=/tmp/out" \
  "GITHUB_OUTPUT=/tmp/out/gha-output.txt" \
  "GITHUB_STEP_SUMMARY=/tmp/out/summary.html" \
  node .github/actions/release-notes/generate/dist/index.js
```

Note the dashes: `INPUT_TARGET-VERSION` is not a valid shell identifier, so it must be set through
`env` rather than the `VAR=value command` prefix form.

Expect roughly 5 minutes for a 3,694-commit minor, seconds for a patch. A minor is the only shape that
reliably exercises the rate-limit and batching paths, so validate against one before trusting a change
to `src/resolve/`.

Build and test:

```bash
cd .github/actions/release-notes
npm ci
npm run typecheck     # tsc --noEmit
npm test              # node --test over test/*.test.ts
npm run build         # rebuilds lint/dist, generate/dist and apply/dist — commit the result
```

The bundles under `lint/dist/`, `generate/dist/` and `apply/dist/` are committed and CI fails if they drift from a
fresh build.

### Applying the labels locally

Use the [Release notes labels](#re-applying-the-labels) workflow first. As a fallback, when it cannot
run, apply the labels from a local checkout: run the apply action on the
`labels.json` of a local generate run, with `dry-run=false` and a token that may write issue and
pull request labels. A re-run is safe: items that already carry the label are skipped.

```bash
env \
  GITHUB_REPOSITORY=camunda/camunda \
  "INPUT_TOKEN=$(gh auth token)" \
  "INPUT_INPUT-DIR=/tmp/out" \
  INPUT_DRY-RUN=false \
  "GITHUB_OUTPUT=/tmp/out/gha-output.txt" \
  "GITHUB_STEP_SUMMARY=/tmp/out/apply-summary.md" \
  node .github/actions/release-notes/apply/dist/index.js
```

What was added and what failed is in `/tmp/out/apply-summary.md` and `/tmp/out/apply-result.json`.

---

## File map

```
src/
  generate.ts        entrypoint: wires every stage, owns the worker pool and batching
  apply-main.ts      entrypoint of apply, dry run or real (apply/index.ts is its pure planner)
  apply/             planner + reports (index.ts), label reader (reader.ts), label writer
                     (writer.ts), orchestration (run.ts)
  range/index.ts     baseline strategy, commit→PR dedupe, merge-back and range-membership rules
  range/walk.ts      the only git calls: merge-base and the first-parent log
  resolve/index.ts   batched GraphQL: commit→PR, PR metadata, ref classification, issue close events
  resolve/warm.ts    serves pre-classified refs to the per-PR resolver without a second round trip
  resolver/index.ts  per-ref REST resolution + the MAX_REFS priority policy (shared with the gate)
  parser/index.ts    section extraction, opt-out detection, reference parsing (shared with the gate)
  attribution/       the unconditional attribution chain and the post-gate anomaly rule
  pipeline/index.ts  one pull request end to end: attribution + backport hop + categorization
  categorize/        title type → section, bot overrides, dependency-update formatting
  delivery/index.ts  released vs partially delivered, from the issue's own close event
  render/index.ts    grouping, both bodies, the four JSON outputs, the unattributed guard
  title/index.ts     title lint and the bot link exemption (shared with the gate)
  types.ts           the reference/resolution types both entrypoints share
  gha.ts             the ~7 Actions toolkit calls this package uses, inlined
  lint.ts            the OTHER entrypoint — the PR-gate. Not part of this flow;
                     documented in README.md

test/                one file per module; the pure modules need no network at all
generate/action.yml  the generator's inputs and outputs
generate/dist/       committed ncc bundle — rebuild with `npm run build`
apply/action.yml     the apply action's inputs and outputs
apply/dist/          committed ncc bundle — rebuild with `npm run build`
```

**Security notes.** Every identifier — owner, repo, SHA, pull request number, cursor — travels as a
GraphQL *variable*, never concatenated into a query document. Git is invoked through `execFileSync`
with an argv array and no shell, so a ref can never be read as a command. Nothing logs the token,
request headers, or a raw response. Anything interpolated into the step summary is HTML-escaped,
because titles and bodies are user-controlled.
