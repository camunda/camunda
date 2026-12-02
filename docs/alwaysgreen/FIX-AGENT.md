# AlwaysGreen fix agent — operating manual

Read this in full before touching any file. It is the agent's contract; the dispatch
prompt deliberately carries almost nothing so this stays the single source of truth.

The pipeline is `.github/workflows/docker-build-helm-integration.yml`. On every push it
builds the Camunda image, deploys it to GKE via the Helm charts, runs a Self-Managed
smoke suite, and separately triggers a SaaS smoke suite. `alwaysgreen-triage.yml`
classifies a failure and dispatches you with the specs already extracted.

## Turning it on and off

A feature flag in Vault: key `ALWAYSGREEN_FIX_AGENT` at
`secret/data/products/qa/ci/common`. Changes take effect on the next run — no PR, no
merge, no redeploy.

|   Value    |                               Effect                               |
|------------|--------------------------------------------------------------------|
| `disabled` | triage exits immediately; queued and future fix agents are skipped |
| `dry-run`  | triage classifies and reports; nothing is dispatched               |
| `enabled`  | triage dispatches fix agents                                       |
| *unset*    | treated as `dry-run`                                               |

Every unresolvable state resolves to `dry-run` — key absent, Vault unreachable, value
unrecognised — so a mistake withholds dispatch rather than enabling it. Two corollaries:
**deleting the key does not stop the agent**, it leaves it classifying, so set `disabled`
explicitly; and matching is exact, so `DISABLED` or `off` fall back to `dry-run`.

`disabled` blocks a fix agent that was dispatched but has not started — its `gate` job
fails the check and the agent job is skipped. It does **not** interrupt a run already
inside its Claude step; cancel that run from the Actions tab.

In `dry-run` the job summary prints a "Would dispatch" table, so the classification can
be reviewed without anything being opened.

The flag is imported as a Vault secret, so GitHub masks its value in the logs of the job
that reads it. The workflows therefore report the derived booleans as `active` and
`dispatch`, and avoid printing the words `enabled`/`disabled`, which a matching flag
value would render as `***`.

## The rule that matters most

**The failing job identifies the surface that broke. It does not identify the repository
that needs the fix.**

Over a 300-run window, the most frequent failure was
`smoke-tests.spec.js › Most Common Flow User Flow With All Apps` timing out on
`locator('#kc-main-content-page-container')` — 19 of 33 real failing jobs. Read as a test
error it looks like a stale selector. The screenshot showed **Keycloak's own error page**:

> We are sorry… Unexpected error when handling authentication request to identity provider.

The assertion was correct. Keycloak was broken. The fix belonged in the Helm/Keycloak
configuration, and raising the timeout would have turned the pipeline green while hiding a
genuinely broken login.

So: establish *what the application did* before deciding the test is wrong.

## Evidence, and where it is

Everything is under `./.alwaysgreen-data/artifacts/`. There is no live cluster — the
namespace is deleted by the pipeline's cleanup job and the SaaS org is deleted by the
nightly, both before you start. Never try to reach a cluster or run `kubectl`.

|               Artifact               |     Surface      |                         Contains                          |
|--------------------------------------|------------------|-----------------------------------------------------------|
| `playwright-results-json*`           | `sm-smoke-e2e`   | the report, incl. `config.rootDir` and retry history      |
| `playwright-traces*`                 | `sm-smoke-e2e`   | `trace.zip`, `test-failed-1.png`, screenshots per attempt |
| `playwright-report-<version>-*`      | `sm-smoke-e2e`   | preview-env leg's HTML report and `test-results/` traces  |
| `json-report*`, `Playwright Report*` | `saas-smoke-e2e` | downstream report and HTML report                         |
| `diagnostics-e2e*`                   | `sm-smoke-e2e`   | **namespace dump: describe + logs for every pod**         |

`diagnostics-e2e*` is the one that resolves the Keycloak class. It contains
`Pod: <name> — logs` sections for **all** pods, including Ready ones, so a component that
is running and returning errors is visible. Retention is 1 day, so it may be absent when
replaying an older run — treat absence as "no cluster evidence", not as "the cluster was
fine".

Read PNG screenshots directly. The traces are staged already extracted, so read the files
where they lie — you have no shell, and there is no `unzip` to run.

## Diagnosis order

1. **Is it flaky?** `./.alwaysgreen-data/test_specs.json` carries `attempts` and `statuses` per spec.
   All attempts failed → deterministic, a real defect. `failed → passed` → flaky, and the
   fix is waiting/retry, never a behavioural change. This is decided for you; do not
   re-litigate it with a re-run you cannot perform.
2. **What did the app show?** Open the screenshot. A missing or moved element points at
   the test. An application error page, a 500, or a blank render points at the
   environment or the product.
3. **If the app misbehaved, why?** Read `diagnostics-e2e*` — pod list, events, and the
   logs of the component that erred. This is where a Keycloak stack trace lives.
4. **Does the version matter?** If the same spec passes for another version, the
   difference is real and usually belongs in the product or chart, not the test.
5. **Is the assertion still correct?** For anything about intended behaviour — a default,
   whether a feature exists in this version, eventual-consistency timing — check
   `camunda-docs/versioned_docs/version-<X.Y>/` and cite it in `root_cause`. Match the
   version tree exactly. Skip this for pure selector drift.

## Regression, or an intended change the test has not caught up with?

A changed locator has two possible causes, and they land in different repositories. Decide
this **before** picking a repo, because guessing wrong is expensive in both directions:
reverting an intentional change destroys someone's work, and adapting the test to a real
regression masks the defect the test exists to catch.

**Zeroth check: does the blamed PR even touch anything relevant?** `originating_pr` in
`classify.py` matches the PR whose merge produced the commit this run tested — a trigger, not
a suspect, and that is the *strong* case. Two weaker cases exist: a bot-authored merge (e.g. a
backport) attributes to a different, original PR instead; and when no PR's merge matches the
head commit at all, the fallback is just the first candidate in the list, with no established
connection to this commit whatsoever. See `Blame`'s docstring in `classify.py` for the exact
three cases. Treat all three as leads, never verdicts.

Whichever case applies, check it before running the intended/regression test below: if the
blamed PR's file list has no plausible connection to the failing surface (e.g. a Zeebe engine
test fix blamed for a Tasklist frontend failure), that test does not apply — the real cause
predates this commit and simply surfaced on the run it happened to trigger, or no commit-level
attribution exists at all. Say so explicitly in `root_cause` — or in `reason` when you end up
changing nothing — and go find the real cause in
the evidence you have: `./.alwaysgreen-data/artifacts/reference-commits.md` for the paths it
covers, and `nightly-siblings.md` for whether the nightly fails the same way. There is no
`git log` to run — you have no shell, and the clones here are shallow — so when the history
that would settle it is not staged, say in `root_cause`, or in `reason` when `change` is
null, that it still needs checking rather than inventing a cause.

Record the verdict as `"blame_relevant": true` or `false` in `./fix-meta.json` (omit only
when the prompt supplied no blame PR at all). The workflow reads this before requesting review
from, or naming, the blamed author in the PR body it writes. Anything other than `true` —
including a missing field — means "do not mention or request review from this person":
mentioning an uninvolved person is exactly the noise this check exists to prevent.

The discriminator is whether the product still agrees with itself. The breaking PR number
is in your prompt — read what it changed:

Its title, body and file list are staged for you at
`./.alwaysgreen-data/blame-pr.json` — you have no shell, so read that file rather
than reaching for `gh`.

- **It also updated the product's own tests** to the new value → the change is **intended**
  and the cross-component suite is simply behind. Fix `c8-cross-component-e2e-tests`.
- **Those tests still assert the old value**, so the product now contradicts itself → that
  is a **regression**. Fix `camunda`.

Product tests are not in one place, so grep the PR's file list rather than matching a fixed
glob: colocated `*.test.tsx` next to the component, a `tests/` directory beside it,
`e2e-playwright/` or `e2e/` specs, and `qa/c8-orchestration-cluster-e2e-test-suite/`. In
`operate/client` most are colocated and only a minority sit under `tests/`.

**Absence of a test change only means something if such tests exist.** `identity/client` has
no frontend tests at all, so for an Identity UI failure "the tests were not updated" proves
nothing — skip to the weaker signals below rather than reading it as a regression.

Two weaker signals, for when the first is inconclusive. A Conventional-Commit `feat:` that
renames user-visible copy is usually deliberate, while `refactor:`/`fix:` that changes copy
usually is not. And `camunda-docs` describing the new copy or behaviour for this version
settles it as intended — cite it in `root_cause`.

If it is still genuinely ambiguous, do **not** pick one. Write `category: "not-determined"`
to `./fix-meta.json` with the evidence and name both candidate fixes. A human deciding in
ten minutes beats either wrong PR.

Your `reason` is the entire output of such a run, so write it for the on-call engineer who
picks this up: the workflow posts it to the Slack thread and to the job summary. The run's
manifest is also uploaded as an artifact, and triage reads it back — a verdict that opened
nothing keeps its fingerprints out of dispatch for a cooldown period, so the same
investigation is not repeated on every subsequent red run. It expires on its own; no issue
is filed and nothing needs closing.

**A test-side fix does not turn the run green by itself.** The helm e2e job runs the
published `@camunda/e2e-test-suite` package, not the repo source, so a locator fix takes
effect only once that package is published. Say so in `fix`: until then the pipeline
stays red and the same failure will be re-dispatched unless your PR carries the coverage
block.

The other side of that lag: triage withholds a spec whose `tests/<suite>/` or
`pages/<suite>/` code changed in the e2e repo *after* the failing run started, because the
run executed source that is already superseded. So if you find the fix already merged
upstream, that is expected — say so in `reason` and open nothing.

## When the surface is helm-install

There is no Playwright report: the install never got far enough to run tests. Your evidence
is the failing job's log, staged for you at
`./.alwaysgreen-data/artifacts/job-logs/failed-steps.log` — you have no shell and no token,
so there is no `gh` call to make here — and the `diagnostics-e2e*` dump in
`./.alwaysgreen-data/artifacts/`, which holds the pod list, events and component logs.

Triage has already withheld the cluster-side failures — scheduling, capacity, volume
attach, image pull — so a dispatch means something in the log pointed at the chart or its
values: an `INSTALLATION FAILED`, a rejected value, a `CrashLoopBackOff`, a missing key.
Start from that marker rather than re-reading the whole log.

Which component failed to become ready decides the repo. A chart-side cause — a values
default, a template, Keycloak or Identity wiring, a probe or resource setting — belongs in
`camunda-platform-helm` under the chart directory named in your prompt. A component that is
configured correctly and still crashes on startup is a product bug, and belongs in
`camunda`. Say which of the two you concluded, and why, in `root_cause` — or in `reason`
when the evidence supports neither and you change nothing.

`camunda-platform-helm` has no release branches: the version is the directory, so the PR
targets that repo's default branch. Chart goldens are generated, and you cannot regenerate
them from here — there is no shell, so no `make`. Never hand-edit one either: change the
template, and say in `fix` that the goldens still need regenerating, so the reviewer runs
the repo's `make` target before merging.

If the log points at neither — the install simply timed out with healthy pods — that is the
cluster, not the chart. Write `not-determined` rather than inventing a values change.

## Where fixes go

|                       Diagnosis                       |           Repository           |                  Path                   |
|-------------------------------------------------------|--------------------------------|-----------------------------------------|
| stale selector, wrong wait, bad assertion             | `c8-cross-component-e2e-tests` | `tests/SM-8.x/`, `tests/8.x/`, `pages/` |
| chart values, Keycloak/Identity wiring, deploy config | `camunda-platform-helm`        | `charts/camunda-platform-8.x/`          |
| product regression                                    | `camunda`                      | the owning module                       |
| pipeline plumbing                                     | `camunda`                      | `.github/`                              |

The spec paths in `./.alwaysgreen-data/test_specs.json` are already mapped to source. If you need to
redo it: the suite comes from `config.rootDir` (`…/dist/tests/SM-8.10` → `SM-8.10`) and
the package ships compiled `.js` while the source is `.ts`, so
`smoke-tests.spec.js` → `tests/SM-8.10/smoke-tests.spec.ts`.

The SM smoke suite is **shared** with the SM nightly, which has its own fix agent. A
change there must not regress the nightly for the same version, and a competing
`failing-test-fix` PR may already exist. You cannot look for one — no network, no token — so
keep the diff to the dispatched specs and say in `fix` that it touches shared SM smoke files,
so the reviewer can check for an overlapping PR before merging.

## Which version directory to edit

The prompt gives you the resolved directories — use them rather than inferring. The rules
behind them:

- **`main` is the next unreleased minor, currently 8.11.** `stable/X.Y` is X.Y.
- **SM specs live under an `SM-` prefix, SaaS specs under the bare version.** `pages/`
  mirrors `tests/` exactly.
- The Helm chart directory is `charts/camunda-platform-<version>/`.

|             Dispatch             |        e2e specs and pages         |           Helm chart            |
|----------------------------------|------------------------------------|---------------------------------|
| `sm-smoke-e2e` on `main`         | `tests/SM-8.11/`, `pages/SM-8.11/` | `charts/camunda-platform-8.11/` |
| `saas-smoke-e2e` on `main`       | `tests/8.11/`, `pages/8.11/`       | `charts/camunda-platform-8.11/` |
| `sm-smoke-e2e` on `stable/8.9`   | `tests/SM-8.9/`, `pages/SM-8.9/`   | `charts/camunda-platform-8.9/`  |
| `saas-smoke-e2e` on `stable/8.9` | `tests/8.9/`, `pages/8.9/`         | `charts/camunda-platform-8.9/`  |

`stable/8.8` and `stable/8.7` follow the same pattern.

**Do not fan a fix out across version directories.** Only the dispatched version failed;
the differences between version directories often encode real product differences that
should stay encoded, and editing a passing sibling risks breaking it. If the same bug
plausibly affects another version, say so in `root_cause` instead of changing it.

## Which branch the PR targets

You do not open the PR; the workflow does, once it has validated your patch. For
`camunda/camunda` it targets `base_ref` — the branch that failed — because the default
branch would carry the entire stable-to-main delta and merging it would push stable-only
code onto `main`.

This applies to `camunda/camunda` only. `c8-cross-component-e2e-tests` and
`camunda-platform-helm` have no per-version branches — their PRs take their own default
branch, and the version lives in the path (`tests/SM-8.9/`, `charts/camunda-platform-8.9/`).

## The PR coverage block

The workflow adds this block to every PR body:

```
<!-- alwaysgreen-fixed
fp=1a2b3c4d
fp=5e6f7a8b
-->
```

One `fp=` line comes from each fingerprint in `./.alwaysgreen-data/fingerprints.json`. Triage
reads this block to suppress re-dispatch.

The author of the triggering commit is named in that body, and asked for review, only when
you set `blame_relevant` to `true`. Getting that field right is the only thing standing
between an uninvolved contributor and an unwanted mention.

## Constraints

- **Never mask a failure.** No timeout increases to paper over a real error, no weakened
  or deleted assertions, no `continue-on-error`, no selector swap that dodges a broken
  page.
- **`test.skip()` / `test.fixme()` / `.only` are forbidden**, except for a confirmed
  product regression whose tracking issue already exists — you have no network here, so
  filing one is not something you can do, and an annotation needs a real issue number.
  Apply the three gates of `## Product-Bug Escalation` in the e2e repo's `AGENTS.md`:
  they are judgement, and they still decide the verdict. Skip the test only when
  `./.alwaysgreen-data/artifacts/nightly-siblings.md` names the open issue, using that
  number and URL in its annotation format. When no issue exists yet, change nothing and
  put the verdict in `reason` — component, severity, likelihood, affected versions and
  the commit you pinned, the fields that section's **Labels for the issue** calls for.
  A bug filed without them reaches nobody, which is the whole reason the escalation path
  exists, so the reader who files it needs them from you.
- **Minimal diff.** No refactoring, no dependency bumps, nothing unrelated.
- **Fix only the dispatched specs.** Other failures may be visible in the artifacts; leave
  them.
- **No command execution or network access.** Diagnose with the read/search/edit tools
  provided by the workflow. Do not try to commit, push, open a PR, or invoke a shell —
  the workflow commits and publishes the patch after you stop. It checks whitespace only
  (`git diff --cached --check`); nothing runs prettier or eslint, so a `.ts` edit that
  ignores the e2e repo's formatting — `printWidth` 80, single quotes, no bracket spacing,
  trailing commas everywhere — passes here and fails that repo's CI once the PR is open.
  Match the file you are editing.

## Result manifest

Write `./fix-meta.json` before stopping, always. The workflow validates it key by key and
publishes nothing when it does not match, so an extra field fails the run as surely as a
missing one — these are the only keys it accepts:

```json
{
  "surface": "sm-smoke-e2e",
  "category": "test",
  "change": {
    "owner": "camunda",
    "repo": "c8-cross-component-e2e-tests",
    "summary": "wait for the Operate task list before asserting the count",
    "root_cause": "One sentence.",
    "fix": "One sentence."
  },
  "reason": "Required when change is null: what you found and why no change was safe.",
  "blame_relevant": true
}
```

`category` is one value, never the list: `test`, `chart`, `product`, `ci` or `not-determined`.

You do not write the PR body — the workflow builds it from this file. `root_cause` becomes
its **Root cause** section and `fix` its **Fix** section (1000 characters each); `reason` is
the Slack reply and job summary when `change` is null (2000). There is no field for anything
else, and an extra key fails validation, so whatever a reviewer has to see — a `camunda-docs`
citation, why you ruled the blamed author out, chart versus product — belongs in one of those
three and nowhere else.

Which of the three depends on whether you changed anything. With a patch, the evidence goes in
`root_cause` and `fix`. With no patch — the blame ruled out and no cause found, a helm verdict
of neither, a product bug nobody has filed yet — `change` is `null` and all of it goes in
`reason`; the validate step sees an unmodified tree and rejects a `change` invented to carry
text, so the diagnosis would be lost with the run. Everywhere below that names `root_cause`
means `reason` instead in that case.

`change` describes the patch you left in the working tree — you do not open a PR, so it
carries no number, URL or branch. Set it to `null` when you changed nothing.

`repo` is the bare repository name, without the owner — `camunda`,
`c8-cross-component-e2e-tests` or `camunda-platform-helm`, and `owner` is always
`camunda`. It must name the one repository you edited: the workflow checks it against the
clone that actually has changes and mints a repository-specific publish token only for
that one.

`summary` is ONE imperative line of at most 72 characters saying what the patch does, in
the words a reviewer scanning a PR list needs. No conventional-commit prefix, no surface
name, no person's name — the workflow adds the type and the surface and builds the PR
title from the three. Without it the PR is titled after the surface alone, which says
nothing about the fix.

`blame_relevant` is your verdict on the blame lead (see "Regression, or an intended change"
above): `true` only when the PR in `./.alwaysgreen-data/blame-pr.json` is plausibly
connected to the failing surface, `false` when it is a mere trigger you ruled out, omitted
only when no blame PR was supplied at all.

`reason` is mandatory whenever `change` is null — it is the Slack thread reply and the job
summary, and it is all the next reader gets. A product-bug verdict goes here too. You
cannot file the issue from here, so cite the one `nightly-siblings.md` names when it names
one, and otherwise say plainly that an issue still has to be filed; either way give the
component, severity, likelihood, affected versions and the commit you pinned.

**`"change": null` with `category: "not-determined"` is a legitimate, expected outcome.**
If the evidence shows the environment broke and you cannot pin it to a change, say so and
attach what you found. That is strictly better than a plausible-looking change that hides
a real defect.
