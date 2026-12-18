# C8 Orchestration Cluster E2E Test Suite

Playwright + TypeScript end-to-end tests for the Camunda 8 orchestration cluster
(Zeebe/Operate/Tasklist/Identity). Lives inside the `camunda/camunda` monorepo at
`qa/c8-orchestration-cluster-e2e-test-suite/`. PRs follow the `camunda/camunda`
contribution workflow; cross-link related Helm or cross-component E2E PRs when applicable.

**Scope:** orchestration-cluster apps only — Zeebe, Operate, Tasklist, Identity.
For multi-app journeys that span Modeler, Optimize, Connectors, or Console (SaaS/SM/C8Run),
use the sibling [`c8-cross-component-e2e-tests`](https://github.com/camunda/c8-cross-component-e2e-tests)
repository instead.

> **Exception — infrastructure smoke checks:** basic startup/accessibility checks for a
> component bundled in this suite's Docker Compose stack (e.g. verifying Optimize starts and
> is reachable) are in scope here, even though they exercise only that component. Deeper
> Optimize/Connectors/Modeler _feature_ coverage still belongs in `c8-cross-component-e2e-tests`.

## Tech Stack

- **Framework**: `@playwright/test` ^1.51.0
- **Language**: TypeScript 5.9
- **Node.js**: 26.10.0 (pinned in `.nvmrc` / `.tool-versions` — use `nvm use` or `asdf install`)
- **Pattern**: Page Object Model (POM) with Playwright fixtures
- **API client**: `@camunda8/sdk`
- **Linting**: ESLint + Prettier (enforced via `npm run lint`)

> Tests are **not** version-segregated inside a single checkout (no `SM-8.x/` or `c8Run-8.x/`
> directories). Instead, each `camunda/camunda` branch (`main`, `stable/8.10`, `stable/8.9`,
> `stable/8.8`, `stable/8.7`) carries its own copy of this directory, and the nightly workflow
> runs each branch's copy against its own build.

## Directory Structure

```
tests/
  api/             # API tests
    v2/            # REST API v2 tests by resource (stateful; run as api-tests project)
    *.spec.ts      # Top-level API spec files (e.g. authentication, cluster, license)
  common-flows/    # Cross-component flow tests
  identity/        # Identity UI tests
  operate/         # Operate UI tests
  tasklist/        # Tasklist UI tests
v2-stateless-tests/
  tests/request-validation/        # ⚠️ AUTO-GENERATED — do not edit by hand
  request-validation-test-generator/  # Generator that emits the specs above from the OpenAPI spec
fixtures.ts        # Playwright fixture definitions (page object DI) — note: at root, not in fixtures/
test-setup.ts      # Shared setup helpers (captureScreenshot, captureFailureVideo)
pages/             # Page Object Model classes (one file per page)
utils/             # Helpers: zeebeClient, waitForAssertion, requestHelpers, cleanup utils, etc.
resources/         # Test data: BPMN files, forms, connector templates
json-body-assertions/    # OpenAPI-driven response assertions (regenerated via npm run responses:regenerate)
config/
  docker-compose.yml         # Local Elasticsearch + Camunda stack
  application.yaml           # RDBMS config template (copy to dist before starting)
  envs/                      # Per-database .env templates (e.g. .env.database.elasticsearch)
```

The request-validation specs under `v2-stateless-tests/tests/request-validation/` are produced by
`request-validation-test-generator/` from `zeebe/gateway-protocol/.../rest-api.yaml`. Each file
carries a `GENERATED FILE - DO NOT EDIT MANUALLY` header. **To change behaviour, edit the
generator (`scripts/`, `src/`) and re-run `npm run regenerate` from the generator directory** —
never patch the generated `.spec.ts` files directly.

## TypeScript Path Aliases

Defined in `tsconfig.json`. Use these consistently in new tests and page objects:

|       Alias       |           Resolves to           |                                          Use for                                          |
|-------------------|---------------------------------|-------------------------------------------------------------------------------------------|
| `@fixtures`       | `fixtures.ts`                   | `import {test} from 'fixtures';` (page-object-injecting test)                             |
| `@setup`          | `./test-setup.ts`               | `captureScreenshot`, `captureFailureVideo`                                                |
| `@pages/*`        | `pages/*`                       | Page object classes — `import {OperateProcessesPage} from '@pages/OperateProcessesPage';` |
| `@requestHelpers` | `utils/requestHelpers/index.ts` | Typed REST API helpers                                                                    |

Example test imports (from `tests/operate/batchOperations.spec.ts`):

```typescript
import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {deploy} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToAppHome} from '@pages/UtilitiesPage';
import {createCancellationBatch, expectBatchState} from '@requestHelpers';
```

## Setup

```bash
# From qa/c8-orchestration-cluster-e2e-test-suite/
npm install
npx playwright install
```

Create a `.env` file in this directory — never commit it:

```env
LOCAL_TEST=true
CORE_APPLICATION_URL=http://localhost:8080
CAMUNDA_AUTH_STRATEGY=BASIC
CAMUNDA_BASIC_AUTH_USERNAME=demo
CAMUNDA_BASIC_AUTH_PASSWORD=demo
ZEEBE_REST_ADDRESS=http://localhost:8080
DATABASE_CONTAINER=<Service name from db/docker-compose.yml>
```

Ensure the ports in your `.env` match those used in the local stack (e.g., 8080, 8081, 8089).

### Other environment variables read by the suite

|         Variable         |                                                    Purpose                                                     |
|--------------------------|----------------------------------------------------------------------------------------------------------------|
| `LOCAL_TEST`             | Required by `npm run test:local` — gates the interactive runner in `runTest.js`                                |
| `PLAYWRIGHT_BASE_URL`    | Overrides default `http://localhost:8080` for all projects                                                     |
| `DATABASE`               | Selects backing database (`elasticsearch`, `opensearch`, `RDBMS`, ...); used by docker compose and `api-tests` |
| `V2_STATELESS_TESTS`     | When `true`, switches Playwright to the stateless `request-validation-tests` project set                       |
| `API_TESTS_ONLY`         | Reporter label flag for nightly API-only runs                                                                  |
| `VERSION`, `DB_NAME`     | Reporter labels (used in Slack title from `playwright.config.ts`)                                              |
| `INCLUDE_SLACK_REPORTER` | `true` activates the Slack reporter (set by CI only)                                                           |

## Running Tests

```bash
# Interactive local test runner (reads .env and prompts for category, browser, and headed/headless mode)
npm run test:local

# Single spec file
npx playwright test --project=chromium tests/operate/your-test.spec.ts

# API v2 tests against RDBMS setup
DATABASE=RDBMS npm run test -- --project=api-tests

# V2 stateless request-validation tests only
V2_STATELESS_TESTS=true npm run test -- --project=request-validation-tests

# Interactive UI mode
npx playwright test --ui

# View the HTML report after a run
npx playwright show-report html-report
```

### Output artifacts

|              Path               |                                   Contents                                    |
|---------------------------------|-------------------------------------------------------------------------------|
| `html-report/`                  | Latest Playwright HTML report (open `index.html`)                             |
| `test-results/`                 | Per-test traces (`trace.zip`), screenshots, videos — only retained on failure |
| `test-results/junit-report.xml` | JUnit XML report                                                              |
| `json-report/results.json`      | JSON results (parsed by the flakiness agent and CI)                           |

Inspect a failing test's trace with `npx playwright show-trace test-results/<test-dir>/trace.zip`,
or upload the `.zip` to https://trace.playwright.dev.

## Playwright Projects

|          Project           |                                        Test match                                         |                                                                   Notes                                                                    |
|----------------------------|-------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------|
| `chromium`                 | `tests/**/*.spec.ts`                                                                      | Main UI tests; excludes `task-panel.spec.ts`, `identity/global-task-listeners.spec.ts`, `tests/api/**`, and `v2-stateless-tests/**`        |
| `chromium-subset`          | `tests/tasklist/task-panel.spec.ts`, `tests/identity/global-task-listeners.spec.ts`       | Sequential teardown of chromium (`workers: 1`)                                                                                             |
| `firefox`                  | Same as chromium                                                                          | Cross-browser variant                                                                                                                      |
| `firefox-subset`           | `tests/tasklist/task-panel.spec.ts`, `tests/identity/global-task-listeners.spec.ts`       | Sequential teardown of firefox (`workers: 1`)                                                                                              |
| `msedge`                   | Same as chromium                                                                          | Cross-browser variant                                                                                                                      |
| `msedge-subset`            | `tests/tasklist/task-panel.spec.ts`, `tests/identity/global-task-listeners.spec.ts`       | Sequential teardown of msedge (`workers: 1`)                                                                                               |
| `api-tests`                | `tests/api/v2/**/*.spec.ts`                                                               | Stateful REST API tests; excludes `clock/`, `usage-metrics/`, `audit-log/`, `job/job-statistics-*`, `global-task-listener/`, `optimize/**` |
| `api-tests-subset`         | `clock/`, `usage-metrics/`, `audit-log/`, `job/job-statistics-*`, `global-task-listener/` | Sequential teardown of api-tests (`workers: 1`)                                                                                            |
| `tasklist-e2e`             | `tests/tasklist/*.spec.ts`                                                                | Tasklist-scoped run                                                                                                                        |
| `tasklist-e2e-subset`      | `tests/tasklist/task-panel.spec.ts`                                                       | Teardown project of tasklist-e2e                                                                                                           |
| `identity-e2e`             | `tests/identity/*.spec.ts`                                                                | Identity-scoped run                                                                                                                        |
| `operate-e2e`              | `tests/operate/*.spec.ts`                                                                 | Operate-scoped run                                                                                                                         |
| `optimize-default-config`  | `tests/api/v2/optimize/default-config.spec.ts`                                            | Single Optimize config test                                                                                                                |
| `request-validation-tests` | `v2-stateless-tests/tests/request-validation/*.spec.ts`                                   | Stateless; set `V2_STATELESS_TESTS=true`                                                                                                   |

Global settings: timeout 12 min, 4 workers, 1 retry, trace/screenshot/video retained on failure.

## Starting a Local Environment

### Elasticsearch (default)

```bash
# From config/
DATABASE=elasticsearch docker compose up -d camunda
```

Ensure `.env` ports match (default `CORE_APPLICATION_URL=http://localhost:8080`).

### RDBMS (Oracle, PostgreSQL, etc.)

```bash
# All commands run from the monorepo root unless noted otherwise

# 1. Build distribution
./mvnw install -Dquickly -T1C -PskipFrontendBuild

# 2. Unpack (stay in monorepo root)
tar -xzf dist/target/camunda-orchestration-cluster-*.tar.gz -C dist/target/

# 3. Copy RDBMS config
cp qa/c8-orchestration-cluster-e2e-test-suite/config/application.yaml \
   dist/target/camunda-zeebe-<version>/config/

# 4. Add JDBC driver (example: Oracle)
curl -L -o dist/target/camunda-zeebe-<version>/lib/ojdbc11.jar \
    https://repo1.maven.org/maven2/com/oracle/database/jdbc/ojdbc11/23.3.0.23.09/ojdbc11-23.3.0.23.09.jar

# 5. Start DB container
docker compose -f db/docker-compose.yml up -d --wait <service-name>

# 6. Start Camunda
cd dist/target/camunda-zeebe-<version>
export SPRING_PROFILES_ACTIVE="broker,consolidated-auth,admin,operate,tasklist"
export CAMUNDA_SECURITY_AUTHENTICATION_METHOD="BASIC"
export CAMUNDA_SECURITY_AUTHORIZATIONS_ENABLED="true"
# ... (see README.md for full env var list)
./bin/camunda
```

## Linting

```bash
npm run lint          # tsc + eslint (CI gate)
npm run lint:fix      # auto-fix eslint issues
```

Always run `npm run lint` before committing. Fix all errors — do not commit with lint failures.

## Key Utilities

|             File             |                          Purpose                           |
|------------------------------|------------------------------------------------------------|
| `utils/zeebeClient.ts`       | Zeebe gRPC/REST client wrapper                             |
| `utils/waitForAssertion.ts`  | Retry wrapper for async assertions                         |
| `utils/waitForItemInList.ts` | Paginated list polling helper                              |
| `utils/requestHelpers/`      | Typed HTTP helpers for REST API tests                      |
| `utils/beans/`               | Shared test fixtures / dependency injection                |
| `utils/*Cleanup.ts`          | Per-resource teardown helpers (roles, users, groups, etc.) |
| `utils/constants.ts`         | Shared test constants                                      |
| `fixtures.ts`                | Playwright fixture definitions extending base test         |

## CI Workflows

|                        Workflow                         |                           Trigger                            |                                                       Link                                                       |
|---------------------------------------------------------|--------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------|
| `c8-orchestration-cluster-nightly-<version>-<type>.yml` | Nightly, per version and type (`e2e`, `api-es`, `api-rdbms`) | [Runbook](docs/nightly-runbook.md)                                                                               |
| `c8-orchestration-cluster-e2e-tests-on-demand.yml`      | Manual                                                       | [Actions](https://github.com/camunda/camunda/actions/workflows/c8-orchestration-cluster-e2e-tests-on-demand.yml) |
| `c8-orchestration-cluster-e2e-tests-pr.yml`             | PRs changing the suite (non-blocking, skipped for forks)     | [Actions](https://github.com/camunda/camunda/actions/workflows/c8-orchestration-cluster-e2e-tests-pr.yml)        |

Nightly results post to Slack `#c8-orchestration-cluster-e2e-test-results`. The schedule, test ownership
and failure handling are in [`docs/nightly-runbook.md`](docs/nightly-runbook.md).

## Branching and Backports

Each supported version lives on its own branch in `camunda/camunda`:

| Version |    Branch     |
|---------|---------------|
| Next    | `main`        |
| 8.10    | `stable/8.10` |
| 8.9     | `stable/8.9`  |
| 8.8     | `stable/8.8`  |
| 8.7     | `stable/8.7`  |

- **New tests / refactors** — land on `main` first, then backport to each affected `stable/8.x` branch
  using the repo's standard backport label (`backport stable/8.x`) once the original PR merges.
- **Nightly failure fixes** — branch off the **affected** stable branch, fix there first, then
  forward-port to newer branches up to `main` so the fix doesn't regress. If the failure also
  reproduces on `main`, land there first and backport instead.
- Each PR should reference the originating nightly run URL in the description so the next on-call
  can audit the trail.
- **While a release is frozen** — the RC is built from `release-X.Y.Z`, so a fix merged to `main`
  or `stable/8.x` in that window does not reach it. Use the `backport release-X.Y.Z` label, never a
  hand cherry-pick; see "Backport to a frozen release branch" under **Nightly Fix Agent**.

## Contributing

- Follow the Page Object Model: page interactions belong in `pages/`, not in spec files.
- Every test must involve at least one core component (Operate, Tasklist, Identity, Zeebe),
  except infrastructure smoke checks that verify a component bundled in the suite's Docker
  Compose stack starts and is accessible (e.g. the Optimize startup check).
- Reviewers must include someone from the Test Automation Team and a product team developer.
- **If your PR changes non-Markdown files of the suite, wait for the automatic suite PR check (`c8-orchestration-cluster-e2e-tests-pr.yml`) to complete before requesting review; for a PR from a fork, a maintainer reviews it, pushes its head commit to a branch in `camunda/camunda` and runs the on-demand workflow against that branch instead.** A Markdown-only PR does not trigger the check and needs no run. PRs without a completed run will be returned. If failures exist, document them in the PR description and confirm they are pre-existing.
- Track work on the [project board](https://github.com/orgs/camunda/projects/178/views/1).
- Avoid introducing new `test.skip()` or `test.fixme()` calls. If a skip is genuinely unavoidable
  (e.g. a confirmed upstream bug blocking the test), it must include a linked issue and a
  rationale comment, and a plan to re-enable it must be tracked on the project board.

## Commit Conventions

Follows the monorepo standard (Conventional Commits, no scope):

```
test: add operate batch cancel assertion for RDBMS
fix: retry flaky identity role assignment check
```

## Code Comments

Every agent below follows these rules for any comment it adds or keeps in a diff.

- Default to no comments. Put implementation rationale, test results, and change history in the PR
  body, not in source comments.
- Add a code comment only when it explains non-obvious behavior, a constraint, invariant, or
  workaround that a future maintainer needs to preserve and cannot infer from the code. Keep it to
  one concise sentence; prefer a code change that makes the intent clear instead. The suite's
  standard patterns are not non-obvious and get no comment: unique IDs per run, and retrying with
  `await expect(async () => {...}).toPass(extendedAssertionOptions)`.
- No comments that restate the next line or the function name. No `Step N:` narration. No emphasis
  banners (⚠️, CAPS).
- No history in code: earlier attempts, run IDs and the old UI or markup go in the PR body.
- Don't repeat an explanation that already exists elsewhere. Put it once on the shared helper or
  constant, or leave it out.
- Keep the suite's existing markers: `// given` / `// when` / `// then`,
  `// Skipped due to bug #<number>: <url>`, and eslint-disable lines with their reason.

## Product-Bug Escalation

Read this whenever you suspect a failure is a **product regression**, not a test defect. A
**product-bug** verdict means: **file (or reuse) a tracking issue against the owning component, then
SKIP the failing test with a bug-linked annotation and open ONE PR carrying that skip.** Skipping is
the only sanctioned way to make a confirmed product regression green — you still must NOT mask it
with a viewport resize, timeout bump, selector tweak, or weakened assertion. **Skipping is allowed
ONLY here** (a confirmed product bug that passes all three gates AND has a filed/linked ticket); for
flakiness, a can't-determine failure, or any other reason, `test.skip()` / `test.fixme()` /
`test.only` remain **absolutely forbidden**.

You may reach a product-bug verdict ONLY after passing **all three gates below, in order**. If any
gate fails, fall back to the normal test-side fix. Product-bug is not an escape hatch for a test you
find hard to fix, and you must never mask a regression with a viewport resize, a timeout bump, or a
weakened assertion (e.g. an Operate variables-scrolling regression must NOT be "fixed" by resizing
the window).

**Gate A — Rule out flakiness.** The failure must be deterministic. You cannot re-run, so use
evidence: every retry attempt in `results.json` failed (a `failed → passed` retry is flakiness — fix
with a wait/retry); and the failure reproduces across both tasklist modes / DBs that share the flow,
or has failed on consecutive nights. If it looks intermittent → flakiness fix, not a product bug.

**Judge each variant separately, and let the worst one decide.** The same test runs under several
variants per version — ES cluster topology (`all-in-one` vs `profiles`), tasklist mode (`v1`/`v2`),
and DB — and each uploads its own `results.json`. Read every variant's report that exists before
ruling on Gate A; never let one variant's verdict stand for the others. A `failed → passed` retry in
one variant does **not** clear Gate A if another variant shows `failed → failed`: the deterministic
variant alone proves the failure is deterministic, and you must go on to Gate B. Variants are
*expected* to disagree when they exercise different code paths — a single-partition cluster can only
reach the states a multi-partition cluster's routing sometimes avoids — so a disagreement is a lead
for Gate B (which change made these topologies diverge?), never a reason to discard the failing one
as noise. State in the PR body which variants you checked and what each one showed.

**Gate B — Pin it to a recent product change.** Identify the owning module (table below) and find
the breaking change. You are already inside the `camunda/camunda` checkout (on `${TARGET_REF}`), so
run `git` from the current directory — do not reference `$ws_dir` (it is not set in your shell):

```bash
git log --since=<YYYY-MM-DD> --oneline -- <module-path>   # e.g. operate/ identity/
# or, for a precise surface:
gh search code --repo camunda/camunda "<aria-label / data-testid / endpoint>" --limit 5 --json path
```

Bound the window with when the test first went red, and inspect the **entire** pass→fail commit
range for a functional product change. **The CI checkout is a shallow clone (`fetch-depth: 1`), so
local `git log`/`git blame` over history returns nothing** — this is exactly why past triage gave up
with "git history unavailable". Pin via the GitHub API (server-side history, no clone needed) rather
than local git:

```bash
# Preferred — works on the shallow CI checkout:
gh api "repos/camunda/camunda/compare/<last-green-sha>...<first-red-sha>" \
  --jq '.commits[] | "\(.sha[0:10])  \(.commit.message | split("\n")[0])"'
# Narrow to a module's files, or find the surface that changed:
gh api "repos/camunda/camunda/compare/<last-green-sha>...<first-red-sha>" \
  --jq '.files[].filename' | grep -E '^operate/|^identity/|^tasklist/'
gh search code --repo camunda/camunda "<aria-label / data-testid / endpoint>" --limit 5 --json path
# Fallback only if you must use local git: unshallow first (slow on this monorepo):
#   git fetch --unshallow   # or: git fetch --deepen=200
```

Get the two boundary SHAs from the nightly run history (the `headSha` of the last green run and the
first red run for this test — see the per-test `✓`/`✘` markers in the run logs).

**Pinning a specific commit (or a documented behavior change) is REQUIRED for a product-bug verdict
— this is the confidence gate. A `suspect_commit` of `"not pinned"` is no longer acceptable.** A real
regression has a cause you can point at. If the pass→fail window contains **no functional product
change** — e.g. only `deps:` dependency bumps, CI, or docs commits — then there is nothing to pin and
the green→red flip is almost certainly environmental / load-driven, not a product defect.
"Deterministic + test looks correct" (Gates A and C) is **not** sufficient on its own: without a
pinned change, confidence is too low to charge the product team with a bug. When you cannot pin the
change, do NOT file a bug — instead, in order:

1. **Harden the test** for the actual failure mode and ship that fix — no bug, no skip. Model it on
   any retry/backoff budget the suite already documents for that surface (e.g. re-drive a command
   through a documented eventual-consistency window, add a proper wait, mirror an existing request
   helper's retry). This is the default outcome for an unpinnable green→red flip.
2. **If the test is already hardened** as much as it reasonably can be — the failure mode is already
   retried/waited and it still fails with no pinnable cause — do NOT file a speculative bug and do
   NOT `test.skip()`. Escalate for **manual / human intervention**: write `{"prs": []}` with a
   `manual_intervention` note in the manifest (root cause unknown, what you ruled out, what hardening
   already exists) and flag it in the Slack thread for a human to investigate.

Only proceed to file a product bug when Gate B is satisfied (change pinned) AND Gates A and C hold.
Never mask the failure with a viewport/timeout/selector tweak or a weakened assertion, and never do a
bare `test.skip()` without a filed/linked ticket. Only re-examine for a test-side cause if Gate A or
Gate C is genuinely in doubt.

**Gate C — Confirm the test is still correct.** The assertion must still match intended behavior,
the selector must target a real element, and the test must not be stale. If the test itself is wrong
→ that is a test fix (Step 4), not a product bug. **For any API test that failed with a non-happy
response (unexpected status, error body, or wrong payload), "still correct" also requires the request
the test SENT to conform to the API agreement** — diff the request (endpoint, method, body shape,
field types, enum casing, params) against `zeebe/gateway-protocol/src/main/proto/v2/*.yaml`. If the
request conforms and the response is still wrong, it is a genuine product bug (escalate; do not change
the test); if the request is malformed or the test is badly planned, fix the test. **If the test uses
the conventional shape that sibling filters use but the contract itself is the outlier and no request
shape works, the contract/spec is the bug — escalate; do NOT rewrite the test to match a broken
agreement (#56636 is exactly this case).** A backend-agnostic failure is, by itself, evidence of
neither a product bug nor a test bug.

### Owning-component routing

Orchestration-suite failures almost always trace to a module inside this same repo (`camunda/camunda`):

|           Failure surface           |           Issue repo            |                 Module path                 |
|-------------------------------------|---------------------------------|---------------------------------------------|
| Operate                             | `camunda/camunda`               | `operate/`                                  |
| Tasklist                            | `camunda/camunda`               | `tasklist/`                                 |
| Identity / authorization / RBA      | `camunda/camunda`               | `identity/`, `authentication/`, `security/` |
| Zeebe / engine / gateway / REST API | `camunda/camunda`               | `zeebe/`, `gateways/`, `service/`           |
| Optimize                            | `camunda/camunda`               | `optimize/`                                 |
| c8Run setup / packaging             | `camunda/camunda`               | `c8run/`                                    |
| Helm chart / deploy config          | `camunda/camunda-platform-helm` | `charts/`                                   |

### Labels for the issue (both owning repos)

Bugs are triaged by their labels, and no automation adds them for you: `camunda/camunda`'s
`opened_issue_labeler.yml` reads only the markers of its bug-report form, and the body this agent
writes has none. Set **all** of the applicable labels on `gh issue create`. When you reuse, reopen,
or append a fingerprint to an existing issue, add the ones it is missing (see step 1).

Both repos in the routing table above — `camunda/camunda` and `camunda/camunda-platform-helm` —
define `severity/`, `likelihood/`, `affects/` and `component/`, so the only per-repo differences are
`qa/automation-found` and the component vocabulary.

|         Label         |                                                                                               Value                                                                                               |
|-----------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `kind/bug`            | Always, in both repos.                                                                                                                                                                            |
| `qa/automation-found` | `camunda/camunda` only — its marker for an automation-found bug. `camunda/camunda-platform-helm` does not define it.                                                                              |
| `component/<x>`       | From the per-repo vocabulary below.                                                                                                                                                               |
| `severity/<x>`        | From the severity rules below. Always, in both repos.                                                                                                                                             |
| `likelihood/<x>`      | `likelihood/high`, because Gate A already proved the failure is deterministic. Use `likelihood/mid` only when it fails in some scenarios or on some nights of the same version and not in others. |
| `affects/<X.Y>`       | The version of the failing run (`8.10` -> `affects/8.10`). Omit it for `main`.                                                                                                                    |

**Standing rule:** a repo only accepts labels it defines. Confirm with
`gh label list --repo <owner>/<repo> --search "<prefix>"` when unsure, and drop a label the repo
does not have rather than letting `gh issue create` fail — but never drop a whole category in
silence: see **Fields you cannot determine** below.

#### `component/` vocabulary

`camunda/camunda`, by failure surface:

|                    Failure surface                    |       `component/` label        |
|-------------------------------------------------------|---------------------------------|
| Identity, Admin UI, authorizations, RBA (8.10+)       | `component/identity`            |
| Management Identity (Self-Managed)                    | `component/management-identity` |
| Operate                                               | `component/operate`             |
| Tasklist                                              | `component/tasklist`            |
| Optimize                                              | `component/optimize`            |
| REST API v2 contract (status codes, filters, OpenAPI) | `component/c8-api`              |
| Engine behavior (BPMN/DMN execution, process state)   | `component/zeebe-engine`        |
| Broker, cluster, partitions, backups                  | `component/zeebe`               |
| Exporters, secondary storage (ES/OS/RDBMS), import    | `component/data-layer`          |
| c8Run packaging or startup                            | `component/c8run`               |
| Cannot tell                                           | `needs component label`         |

`camunda/camunda-platform-helm`:

|                                                            Failure surface                                                             |                                   `component/` label                                   |
|----------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------|
| Chart templating, values, install/upgrade itself                                                                                       | `component/helm`                                                                       |
| A component's chart config (Operate, Tasklist, Optimize, Zeebe, Identity, Console, Connectors, Web Modeler, Elasticsearch, monitoring) | the matching `component/<name>`                                                        |
| Shared/core chart wiring                                                                                                               | `component/core` or `component/orchestration`                                          |
| Cannot tell                                                                                                                            | omit `component/` and say so in the comment (this repo has no "needs component" label) |

#### Severity

Severity follows [CONTRIBUTING.md](https://github.com/camunda/camunda/blob/main/CONTRIBUTING.md#severity-and-likelihood-bugs)
and applies in both repos:

- `severity/critical` — **data loss** (user data deleted, lost or corrupted, for example entities
  gone after an upgrade) or **unauthorized access** (a user without the permission reaches data or
  actions). There is no workaround.
- `severity/high` — a user-facing flow is blocked and no workaround is known, or the only
  workaround is very complex (a login fails, an action in the UI cannot complete).
- `severity/mid` — a noticeable impact with a known, simple workaround (the same action works
  through the REST API, another UI path, or another filter). Name the workaround in the body.
- `severity/low` — little impact on users: a wrong status code for invalid input, a cosmetic
  defect, log noise.
- `severity/unknown` — only when you genuinely cannot tell without a deep investigation, **and**
  only together with the comment required below. Never omit severity instead.

When you hesitate between two severities, take the higher one. Give the reason in the `### Severity`
section of the body.

**Exact strings matter.** Use `severity/mid`, never `severity/medium` — `camunda/camunda` defines
both, and `severity/mid` is the one CONTRIBUTING.md documents.

#### Fields you cannot determine

Never omit a required category in silence. When you cannot confidently determine the component, the
severity, or the affected version:

1. **Apply the marker label** where the repo has one. **Both repos define `severity/unknown` and
   `likelihood/unknown`**, so those categories are never left unset. Only the component marker is
   repo-specific: `camunda/camunda` has `needs component label`; `camunda/camunda-platform-helm`
   has none, so omit `component/` there and rely on the comment.
2. **Always post a comment** naming each field and why. The comment is the part that works in both
   repos, so it is mandatory even where a marker label exists:

   ```bash
   gh issue comment <n> --repo <owner>/<repo> --body \
     "Automated triage could not determine **<field>**: <reason>. Please set it during triage."
   ```

   One comment listing every undetermined field is enough — do not post one per field.

Never change a `component/`, `severity/`, `likelihood/` or `affects/` label that a person already
set on an existing issue. Add only the categories that are missing.

#### Team board routing — why the `component/` label is load-bearing

**Never add the issue to a project board yourself.** `gh project item-add` needs a `project` scope
the qa-processes App token does not carry, and every owning repo already automates it. What those
automations route on is the **`component/` label you set at creation** — so an issue filed without
one reaches no team. It lands on the catch-all Quality Board, where nobody owns it. That is the
single most consequential reason the label table above is mandatory.

This works on creation: labels passed to `gh issue create` do emit `labeled` webhook events, so
`camunda/camunda`'s `add-to-projects.yml` — which triggers on `labeled`, **not** `opened` — fires for
issues this agent files. [camunda/camunda#60836](https://github.com/camunda/camunda/issues/60836) is
the counter-example worth remembering: filed by the bot with only `kind/bug`, it reached no team
board until a human added `component/optimize` six weeks later.

`camunda/camunda` — `.github/workflows/add-to-projects.yml`:

|            `component/` label you set             |                                                                                 Team board it routes to                                                                                  |
|---------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `operate`, `tasklist`, `optimize`, `zeebe-engine` | [Core Features #173](https://github.com/orgs/camunda/projects/173)                                                                                                                       |
| `c8-api`                                          | [Core Features #173](https://github.com/orgs/camunda/projects/173) **and** [CamundaEx #182](https://github.com/orgs/camunda/projects/182)                                                |
| `zeebe`                                           | [Core Features #173](https://github.com/orgs/camunda/projects/173) **and** [Distributed Systems / ZDP #92](https://github.com/orgs/camunda/projects/92) — added to both, unconditionally |
| `data-layer`                                      | [Data Layer #184](https://github.com/orgs/camunda/projects/184)                                                                                                                          |
| `identity`, `management-identity`                 | [Identity #209](https://github.com/orgs/camunda/projects/209)                                                                                                                            |
| `c8run`                                           | [Distribution #33](https://github.com/orgs/camunda/projects/33)                                                                                                                          |
| `needs component label`                           | ⚠️ **no team board** — only the Quality Board                                                                                                                                            |

`kind/bug` additionally puts it on the [Quality Board #187](https://github.com/orgs/camunda/projects/187) regardless of component.

The other repo in this agent's routing table:

|              Repo               |                             What routes it                              |                                      Board                                       |
|---------------------------------|-------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| `camunda/camunda-platform-helm` | `.github/workflows/add-new-issue.yaml`, unconditional on issue creation | [Distribution #33](https://github.com/orgs/camunda/projects/33), + Quality Board |

It routes whatever labels you set, so the `component/` label matters there for triage rather than
for routing — but it is still mandatory, and `camunda-platform-helm` has no severity label, so the
`Severity` section of the body is the only record of that.

#### Use the target repo's own bug template

**Every repo's template is different — read it before filing** and use *its* section headings:

```bash
gh api "repos/<owner>/<repo>/contents/.github/ISSUE_TEMPLATE" --jq '.[].name'
```

A body that matches the template is what makes the issue triageable by the people who own it, and
in some repos (`camunda/camunda-platform-helm`) an automation parses those exact headings.

Five things this agent must record **in every repo**, whatever the template looks like:
**Current behavior vs Expected behavior**, **Environment**, **Version**, **Severity**, and the
**`Fingerprint:`** line. When the repo's template has no section for one of them, append it under its
own heading rather than dropping it — `Severity` especially, since several repos have no severity
label and the body is then the only record of it.

|           Owning repo           |                     Its bug template                     |                                                                                                                                                      Headings to use                                                                                                                                                       |
|---------------------------------|----------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `camunda/camunda`               | `.github/ISSUE_TEMPLATE/1. bug_report.yml`               | The canonical shape below — it is modelled on this template.                                                                                                                                                                                                                                                               |
| `camunda/camunda-platform-helm` | `.github/ISSUE_TEMPLATE/issue.md` (markdown, not a form) | Its own `##` headings, exactly: `## Description`, `## Expected vs Actual Behavior`, `## Steps to Reproduce`, `## Acceptance Criteria`. **Its AI triage reads this body to assign labels and severity**, so keep the headings verbatim; append `## Environment`, `## Version`, `## Severity` and `## Rootcause` after them. |

When a repo has no usable bug template, use the canonical shape in step 2 of
**Filing the bug ticket** below — it is `camunda/camunda`'s, and the most complete of the Camunda
templates.

### Filing the bug ticket (dedupe FIRST)

> **Token:** use the default `GH_TOKEN` (the qa-processes App token) for ALL `gh` calls FIRST —
> filing/searching issues in `camunda/camunda` and Gate B lookups; qa-processes generally already
> has the access. ONLY if a call fails (e.g. filing in a different repo such as
> `camunda/camunda-platform-helm`) retry the SAME command once with the fallback PAT
> `GH_TOKEN="$GH_PAT" gh ...`. Always qa-processes first; the PAT is a backup.

1. **Compute the fingerprint** — `sha256` of `<version>::<file>::<test_name>`, first 8 chars (MUST
   match the triage dispatcher exactly so it can suppress re-dispatch):

   ```bash
   FP=$(printf '%s::%s::%s' "<version>" "<file>" "<test_name>" | sha256sum | cut -c1-8)
   ```

   **Search for an existing issue** (the marker is globally unique):

   ```bash
   gh search issues "nightly-product-bug fp=${FP} is:issue" --owner camunda --state all \
     --limit 1 --json number,url,state,repository --jq '.[0]'
   ```

   - Open issue exists → reuse it (comment with this nightly run); do NOT file a new one.
   - Closed issue for the same FP → reopen (`gh issue reopen`) and comment, then reuse its URL.
   - **Also check for a human-filed bug that predates this automation** (no fingerprint marker):
     `gh search issues "<key symptom words> is:issue" --owner camunda --state open --json number,title,url,repository`
     and scan titles for the same regression (e.g. #55864 "Variable list is no longer scrollable").
     If you find a clear match, **reuse it** instead of filing a duplicate: comment linking this
     nightly run, then **append** the fingerprint line to its body so future runs dedupe and the
     dispatcher suppresses it. Preserve the existing body and use real newlines (a literal `\n` in
     `--body` is written verbatim, not a newline):

     ```bash
     body=$(gh issue view <n> --repo <owner>/<repo> --json body --jq .body)
     printf '%s\n\nFingerprint: nightly-product-bug fp=%s\n' "$body" "${FP}" \
       | gh issue edit <n> --repo <owner>/<repo> --body-file -
     ```

     Put its URL in `fix-meta.json`.

   - In **every** case above, also add the labels the issue is missing (see **Labels for the issue
     (both owning repos)**) — a reused or human-filed issue is exactly where severity and component
     are most often absent:
     `gh issue edit <n> --repo <owner>/<repo> --add-label "<label>,<label>"`. Drop a label the repo
     does not define, never change one a person already set, and post the comment required by
     **Fields you cannot determine** if a category stays unset.

2. **File the issue** when none exists, using **that repo's own** bug template (see **Use the
   target repo's own bug template** above). Whatever the template, the four dropdowns a Camunda form
   would ask for — Component, Affected version, Severity, Likelihood — are carried by the **labels**
   instead, which is why every one of them is mandatory above. The shape below is
   `camunda/camunda`'s; adapt its headings per the table above when filing in
   `camunda/camunda-platform-helm`. Do **not** write the form's HTML markers
   (`<!-- Component -->`, `<!-- Severity -->`) into the body: that hands label selection back to
   `opened_issue_labeler.yml`, whose regexes have mislabelled bot issues before, and it hides from
   the command which labels were actually set. You MAY use the repo's `create-issue` skill instead,
   but only if the result carries the same sections, the same labels, and the fingerprint line:

   ```bash
   # every label from "Labels for the issue (both owning repos)"
   # Quote each label: `needs component label` holds spaces.
   # camunda/camunda:
   LABELS=(--label kind/bug --label qa/automation-found --label "component/<x>" \
     --label "severity/<x>" --label "likelihood/<x>" --label "affects/<X.Y>")
   # camunda/camunda-platform-helm (no qa/automation-found there):
   # LABELS=(--label kind/bug --label "component/<x>" \
   #   --label "severity/<x>" --label "likelihood/<x>" --label "affects/<X.Y>")

   gh issue create --repo <owner>/<repo> \
     --title "<module>: <one-line symptom> (nightly <version>)" \
     "${LABELS[@]}" \
     --body "$(cat <<'BODY'
   Detected by orchestration-cluster nightly triage. The failing test is **correct** and the failure
   is **not flaky** — it traces to a recent product change.

   ### Description
   <one-line symptom, in product terms rather than test terms>

   ### Steps to reproduce
   1. Run `<file>` › `<test_name>` (<test_type>) on <version>.
   2. See the nightly run: <e2e / api run URL>

   ### Current behavior
   <what the screenshot / trace / error actually shows the product doing>

   ### Expected behavior
   <what the assertion expects, and the docs reference if the behavior is documented>

   ### Environment
   SM
   <!-- the template's Environment dropdown is SM / SaaS / SaaS & SM; this suite runs SM -->
   **Secondary storage:** <Elasticsearch | OpenSearch | RDBMS (<vendor>)> — <any scenario flags>

   ### Version
   <X.Y> (branch `<stable/X.Y | main>`)

   ### Workaround
   <the workaround that justified severity/mid, or "none known">

   ### Severity
   <severity label> — <one-line reason>

   ### Rootcause
   <commit sha + subject, or PR #, or docs reference, or "not pinned">

   ### Triage
   - **Nightly run(s):** <e2e / api run URLs>
   - **Triage run:** <triage_run_url>

   Fingerprint: nightly-product-bug fp=<FP>
   BODY
   )"
   ```

   The `Fingerprint:` line is **mandatory**. Keep every `###` heading even when a value is unknown:
   write "not determined — see comment" under it and post the comment required by **Fields you
   cannot determine**. If a label is rejected, check its name against the tables above and retry;
   drop only a label the repo genuinely does not define (an `affects/<X.Y>` that does not exist yet,
   or `qa/automation-found` in `camunda/camunda-platform-helm`). Never drop a whole category without
   the explaining comment.

3. **Skip the failing test with a bug-linked annotation**, static `test.skip(...)` form, with the
   annotation comment on the line directly above — exact format, no deviation:

   ```ts
   // Skipped due to bug #<number>: <issue-url>
   test.skip('<exact test title>', async ({ ... }) => {
   ```

   Skip only the failing test (not the whole `describe`) unless every test in the block shares the
   bug. Lint the changed file.

4. **Open ONE PR** with the skip(s): `test:` type (commitlint rejects `fix:` for test-only changes),
   title like `test: skip <spec> pending bug #<number>`, body linking the issue + nightly/triage
   runs. All product-bug skips for this dispatch go in the same branch + PR.

5. Record the verdict in `/tmp/fix-meta.json` (see the product-bug schema in **Result manifest**) —
   the skip PR goes in `prs`, the issue(s) in `product_bugs` — and stop.

---

## Time Budget and Incremental Checkpointing

This applies to every agent invoked from `c8-orchestration-cluster-e2e-nightly-fix.yml` —
both the Nightly Fix Agent and the Workflow-Level Failure Fix Agent below. The calling
workflow passes your deadline as a single absolute unix epoch in the prompt (computed from
the job's own start time plus a safety margin under its `timeout-minutes`, so it already
accounts for however long this run's setup steps took — you don't need to add anything to
it or otherwise adjust it).

The job's `timeout-minutes` is a hard GitHub Actions cutoff: past it, the step is killed
mid-process with no signal your code can catch and no chance to write anything. A run that
has fixed 2 of 5 dispatched failures but only writes `/tmp/fix-meta.json` once, at the very
end, reports **zero** fixes if it is killed while working on the 3rd — even though real,
committable work already exists. Your deadline is set below that hard cutoff specifically
so you have room to stop yourself first.

**Rules:**

- **Track elapsed time.** Compare `$(date -u +%s)` against the deadline epoch you were
  given; the budget is exhausted once current time passes it.
- **Order work cheapest-first.** When a dispatch has multiple independent root causes,
  handle the ones needing only the docker-compose (ES) environment before any needing the
  Live Docker Verify RDBMS path — a from-source Maven build is by far the most expensive
  single step available to you, and starting one you can't finish wastes the remaining
  budget on nothing.
- **Checkpoint `/tmp/fix-meta.json` at every milestone as a running snapshot of "done so
  far" plus "still pending"** — not only once at the very end, and not only once per
  root-cause group. The Live Docker Verify loop (below) is itself the most likely place to
  be cut off, since it is the most expensive part of the work, so both sides of that
  snapshot must already be on disk *before* that loop runs, not only after it concludes or
  after every entry has been looked at:
  1. **Before triaging anything, or doing any other setup** (downloading artifacts,
     starting Live Docker Verify, etc.) — this is a required first action, not an optional
     one: every dispatched entry is pending, so write
     `{"prs": [], "unaddressed": [...every entry from /tmp/test_specs.json...]}` before
     you do anything else. Skipping this because you expect to finish quickly is exactly
     how this section's whole premise fails: it recreates the original all-or-nothing gap
     if you are killed before reaching your next checkpoint. (The calling workflow already
     seeds `/tmp/fix-meta.json` with this exact shape before invoking you, as a floor for
     the case where you are killed or fail before your first tool call — your own write
     here immediately supersedes that seed with a live one and is still required, not a
     nice-to-have, since it is what keeps the manifest current from then on.)
  2. **The moment a PR is opened** for a root-cause group — rewrite the manifest: add the
     PR (omitting `verify`, which defaults to `"skipped"` and correctly leaves the PR in
     draft) *and* remove every test it covers from `unaddressed`. If you are killed
     anywhere inside the Live Docker Verify loop that follows, this PR is still reported,
     and every other still-untouched entry is still listed as pending — not silently
     merged into "must have been fine" by omission.
  3. **The moment the Live Docker Verify loop concludes** for that PR — rewrite the same
     PR entry with the real outcome (`verified` / `unverified` / `not-reproduced`);
     `unaddressed` doesn't change here, those tests already left it in step 2.
  4. Same rule for a product-bug skip PR and for an entry marked `not-reproduced` at the
     reproduce gate — resolve it and remove it from `unaddressed` the moment its fate is
     decided, not batched up for later.

  Every write replaces the whole file with the full current truth — every PR opened so far
  plus everything still pending — rather than appending or only tracking whichever one you
  happened to touch most recently. This way a hard cancellation at *any* point still
  reports both what actually got finished and what didn't, instead of only whichever of
  the two your last write happened to cover.

  **Write each checkpoint atomically.** Truncating `/tmp/fix-meta.json` in place (e.g. a
  plain `>` redirect) leaves a window where a hard cancellation catches it empty or
  half-written — corrupt JSON that breaks every downstream `jq` call and throws away the
  very progress this checkpoint exists to preserve. Write the new content to a temp file
  (e.g. `/tmp/fix-meta.json.tmp`) and `mv` it over `/tmp/fix-meta.json` instead — the
  rename is atomic, so the file is always either the last complete checkpoint or the new
  one, never a torn mix of both.

- **Stop starting new root-cause groups once fewer than ~10 minutes of budget remain.**
  Because `unaddressed` has been kept current all along (see above), there is nothing
  extra to compute at this point — the untouched entries are already sitting there from
  your last checkpoint. Leaving them dispatched-but-untriaged is fine; the next nightly
  triage cycle re-dispatches whatever is still failing. Going silent about *which* entries
  those were is not.

- **Never let the file go unwritten.** If you are cut off before finishing anything at all,
  the very first checkpoint from step 1 above already covers you — that's the whole reason
  it exists as its own step rather than being deferred to "whenever you get around to it."

---

## Nightly Fix Agent

This section is read automatically by the Claude Code agent dispatched from
`c8-orchestration-cluster-e2e-nightly-triage.yml`. It defines the agent's
diagnosis steps and operating constraints.

### Context the agent receives

The triage workflow writes `/tmp/test_specs.json` before invoking the agent.
Each entry is one failing test:

```json
{
  "file": "tests/operate/processInstancesFilters.spec.ts",
  "test_name": "Filter process instances by parent key, date range, and error message",
  "error": "TimeoutError: locator.click: Timeout 10000ms exceeded.\n  - waiting for getByRole('menuitem', { name: 'Operation Id' })\n",
  "test_type": "e2e",
  "tasklist_mode": "v2"
}
```

For API entries, `test_type` is `"api"` and `tasklist_mode` is absent;
`database` is set (`"elasticsearch"` for ES nightlies, e.g. `"Postgres 17"`
for RDBMS).

`file` is **relative to this test suite** (`qa/c8-orchestration-cluster-e2e-test-suite/`).
To read the test code, open
`qa/c8-orchestration-cluster-e2e-test-suite/<file>`.

The agent is also given the failing nightly run IDs via env vars:
`E2E_RUN_ID`, `API_ES_RUN_ID`, `API_RDBMS_RUN_ID`. Empty string means that
test type did not fail (or does not exist for this version).

### Diagnosis steps

**Step 1 — Download nightly artifacts.** Run this block as-is (env vars are
already exported by the calling workflow):

```bash
mkdir -p /tmp/nightly-artifacts

if [ "$HAS_E2E" = "true" ] && [ -n "$E2E_RUN_ID" ]; then
  for mode in v1 v2; do
    # 8.7 has no v2, main has no v1 — gh silently no-ops on missing patterns
    gh run download "$E2E_RUN_ID" --repo "$REPO" \
      --pattern "json-report-nightly-e2e-${SAFE_VERSION}-${mode}" \
      --dir "/tmp/nightly-artifacts/e2e-${mode}" 2>/dev/null || true
    gh run download "$E2E_RUN_ID" --repo "$REPO" \
      --pattern "html-report-nightly-e2e-${SAFE_VERSION}-${mode}" \
      --dir "/tmp/nightly-artifacts/e2e-${mode}-html" 2>/dev/null || true
  done
fi

if [ "$HAS_API_ES" = "true" ] && [ -n "$API_ES_RUN_ID" ]; then
  # The trailing -* is REQUIRED: the ES API nightly runs the suite twice, under
  # two cluster topologies, and uploads one report per topology
  # (json-report-nightly-api-<safe_version>-all-in-one and -profiles).
  # Without the wildcard this pattern matches NOTHING and the 2>/dev/null
  # swallows it, leaving you with an empty api-es/ and no ES evidence at all.
  gh run download "$API_ES_RUN_ID" --repo "$REPO" \
    --pattern "json-report-nightly-api-${SAFE_VERSION}-*" \
    --dir /tmp/nightly-artifacts/api-es 2>/dev/null || true
fi

if [ "$HAS_API_RDBMS" = "true" ] && [ -n "$API_RDBMS_RUN_ID" ]; then
  # Only download the DB-specific artifacts that have failing tests
  jq -r '[.[] | select(.test_type == "api" and .database != null
           and .database != "" and .database != "elasticsearch")
           | .database] | unique[]' /tmp/test_specs.json | while read -r db; do
    gh run download "$API_RDBMS_RUN_ID" --repo "$REPO" \
      --pattern "json-report-nightly-api-rdbms-${SAFE_VERSION}-${db}" \
      --dir "/tmp/nightly-artifacts/api-rdbms" 2>/dev/null || true
  done
fi
```

Resulting layout:

```
/tmp/nightly-artifacts/
  e2e-v1/        json-report-nightly-e2e-<safe_version>-v1/results.json
  e2e-v1-html/   html-report-nightly-e2e-<safe_version>-v1/...   ← contains screenshots
  e2e-v2/        json-report-nightly-e2e-<safe_version>-v2/results.json
  e2e-v2-html/   html-report-nightly-e2e-<safe_version>-v2/...
  api-es/        json-report-nightly-api-<safe_version>-all-in-one/results.json
  api-es/        json-report-nightly-api-<safe_version>-profiles/results.json
  api-rdbms/     json-report-nightly-api-rdbms-<safe_version>-<db>/results.json
```

**The ES API suite runs under two cluster topologies, and you get one report for
each**: `all-in-one` is a single-partition cluster, `profiles` is
multi-partition. They are not duplicates — a test can legitimately pass in one
and fail in the other, because partition count changes which code path answers
(a request routed round-robin can land on a partition in a different state).
Read **both** before drawing any conclusion from either, and see Gate A in
`## Product-Bug Escalation`. For RDBMS the topology is already baked into the
`database` field of `/tmp/test_specs.json` (e.g. `"MSSQL 2025-profiles"`), so
that pattern needs no wildcard.

Screenshots from Playwright's HTML report live under
`html-report/.../data/*.png`. You can read PNGs directly — use them as the
primary signal for E2E diagnosis.

**Step 2 — Read the test file.** Open
`qa/c8-orchestration-cluster-e2e-test-suite/<file>` from the test spec.
Read any imported page objects under
`qa/c8-orchestration-cluster-e2e-test-suite/pages/` and helpers under
`qa/c8-orchestration-cluster-e2e-test-suite/utils/`.

**Step 3 — Form a hypothesis.** Match the screenshot and/or error message to
a specific assertion or action. Typical patterns:

- **Element not found within timeout** — the previous step did not finish
  rendering. Add a `expect(...).toBeVisible()` or `waitFor({state: 'visible'})`
  before the click. Do NOT use `page.waitForTimeout()` — it is banned.
- **Stale element / re-render race** — wrap the action in a retry helper if
  one exists in `utils/`, or split into smaller steps.
- **Auth / cookie state lost between describes** — check `beforeEach` for a
  missing `context.clearCookies()` or login step.
- **Header/toolbar collapses into a menu, or a column disappears, at the
  suite's default viewport** — the product added or changed a responsive
  breakpoint (e.g. a Carbon `MenuButton` replacing individual buttons below
  `xlg`, or a table column that is conditionally unmounted, not just hidden,
  below some width). This is a UI change, not a regression: find and use the
  real replacement — open the collapsed menu and click the item by its
  accessible name, scroll to reveal content that is genuinely present but
  off-screen, or use an always-visible equivalent (a different filter, tab,
  or list column) instead of the collapsed control. Verify which case you're
  in by reading the component source or inspecting the live app — element
  merely hidden by CSS vs. actually removed from the DOM call for different
  fixes. Never pin or widen `test.use({viewport})` / `page.setViewportSize()`
  to route around this — see Constraints.
- **API response shape change** — only a test-side fix is in scope if the
  test was asserting on a field that legitimately moved/renamed. If the
  endpoint regressed, this is a product bug — see Step 4.
- **Any unexpected / non-happy API response** (an unexpected status — 4xx *or*
  5xx — an error body, or a wrong/empty payload) — before deciding, check the
  request the test SENT against both the API agreement AND the established
  convention. Diff the request (endpoint, method, body shape, field types, enum
  values/casing, params) against the OpenAPI/proto contract in
  `zeebe/gateway-protocol/src/main/proto/v2/*.yaml`, compare with how sibling
  filters are queried (they share conventions — e.g. every enum filter is a single
  `field: {$in: [...]}` property), and re-read what the test verifies. Then decide:
  - **Request conforms and matches the test's intent, but the response is still
    wrong** → the product is misbehaving → **product bug** (Step 4); do NOT change
    the test to pass.
  - **Request is malformed / the test is badly planned** (wrong body shape, field
    type, enum casing, or endpoint) → **fix the test**, even when it looks
    well-formed.
  - **The contract/spec ITSELF is the bug** — the test uses the conventional shape
    that every sibling filter uses, yet the contract is the outlier and NO request
    shape works → escalate as a **product/spec bug** (Step 4). Do NOT rewrite the
    test to match a broken agreement — that masks the bug. "Contradicts the
    contract" is a test fix ONLY when the contract agrees with the convention; if
    the contract is the outlier, the contract is wrong.

  A backend-agnostic failure (same on ES and RDBMS) is by itself evidence of
  neither a product nor a test bug — a malformed request AND a broken contract both
  fail on every backend; decide by conformance to the *convention*, not the literal
  contract alone. Worked example (#56636): `eventTypes` is declared as an *array*
  while every other enum filter is a single `{$in: [...]}` property, so both
  `eventTypes: {$in: [...]}` (convention → "cannot be parsed") and
  `eventTypes: [{$in: [...]}]` (matches the array spec → "Type definition error")
  fail → the *spec* is the outlier → **product/spec bug: skip & escalate**, NOT a
  test fix.

**Step 4 — Decide: fix or stop.**

If a minimal test-side fix exists, apply it (Step 5 below).

If the failure is a **product regression** (e.g., a 500 from the server, a panel that never renders
despite a correct backend response, an authorization regression, lost scrolling) and no test-side
change is reasonable, follow **`## Product-Bug Escalation`**: pass Gate A (not flaky), Gate B (pin
the recent product change), Gate C (test still correct), then **file/reuse a tracking issue** against
the owning module, **skip** the failing test with the `// Skipped due to bug #<number>: <url>`
annotation, and open ONE skip PR (the skip PR goes in `prs`, the issue in `product_bugs`). Never mask
the regression with a viewport / timeout / selector tweak or a weakened assertion **instead of**
skipping.

### Apply the fix

1. The repo is already on the correct target branch (`stable/<version>` or
   `main`). Verify with `git status`.
2. Create a fix branch using the exact `fix/nightly-...` slot named in your prompt
   (it includes the cost bucket on a triage dispatch, and is version-only on a
   manual run): `git checkout -b <branch-slot><short-slug>`
3. Edit files under `qa/c8-orchestration-cluster-e2e-test-suite/` only.
   Touch page objects when the selector itself is wrong; touch utilities
   only when multiple tests share the same root cause.
4. Lint changed files:

   ```bash
   cd qa/c8-orchestration-cluster-e2e-test-suite
   npx prettier --write <changed-files>
   npx eslint <changed-files> --fix
   ```

   Fix any remaining eslint errors before committing.

5. Commit with `test:` (NOT `fix:` — see above on Conventional Commits):
   `git commit -m "test: <one-line description> (nightly ${VERSION})"`

6. Push: `git push -u origin <branch-slot><slug>` (the same slot from step 2)

7. Check for existing open PRs before opening a new one:

   ```bash
   gh pr list --repo camunda/camunda \
     --search "is:open label:failing-test-fix" \
     --json number,title,baseRefName,headRefName
   ```

   If an open PR targets the same `stable/<version>` for the same root
   cause: comment on it with your additional diagnosis; do not open a
   second PR.

8. Open a PR targeting the same base branch you are on, label
   `failing-test-fix`. Body must include:

   - Root cause analysis
   - List of fixed tests (file + name)
   - Link to the failing nightly run(s)
   - Link to the triage run

   **Open it ready for review, NOT a draft** — do not pass `--draft`.
   Copilot's automatic review never fires on a draft, and the calling workflow
   waits for that review so the Review-Response Agent can answer every comment
   in this same run, before a human ever opens the PR (see
   `## Review-Response Agent`). The Live Docker Verify loop below still owns
   the PR's final state: an `unverified` outcome demotes it back to draft, but
   only after the review round has run.

### Live Docker Verify

Unlike the c8-cross-component-e2e-tests SM fix agent, there is no standing
cluster to reconnect to here — nightly runs entirely inside the ephemeral
GitHub Actions runner via Docker Compose (or, for RDBMS, a Maven-built local
binary). So instead of reconnecting to a live cluster, **stand up a fresh one
and verify against it**, using the same general loop:

1. **Set up the environment** with the branch you're already on (this reads
   `qa/c8-orchestration-cluster-e2e-test-suite/config/docker-compose.yml` —
   or, for RDBMS, builds from source — from *this* checkout, so it always
   matches the code you're fixing, including on `stable/8.7`'s pre-consolidation
   shape):

   ```bash
   cd qa/c8-orchestration-cluster-e2e-test-suite
   nvm install "$(cat .nvmrc)" && nvm use "$(cat .nvmrc)"
   npm ci && npx playwright install --with-deps chromium

   # For any test_type: "api" entry whose database is a real RDBMS engine
   # (anything other than "elasticsearch"), do NOT provision that engine —
   # use the same single H2-in-memory setup the on-demand workflow's RDBMS
   # job already uses (fast, no container, no per-engine matrix):
   ./scripts/start-verify-env.sh h2 [v1|v2]

   # Otherwise (e2e or api-es entries):
   ./scripts/start-verify-env.sh es [v1|v2]
   ```

   **The second argument matters for e2e failures — pass the dispatched
   test's `tasklist_mode` field verbatim.** Running the wrong Tasklist
   generation can silently fail to reproduce a v1-specific bug, or "verify"
   a fix that was never actually exercised in the mode that failed —
   `CAMUNDA_TASKLIST_V2_MODE_ENABLED` has to be set at container-creation
   time (ES path) or as a server env var before starting the binary (H2
   path), matching exactly how the on-demand workflow's own matrix does it.
   Omit it for api entries — `tasklist_mode` is absent from those because
   on-demand's own API-ES and API-RDBMS jobs have no `tasklist_mode` matrix
   dimension at all (only `camunda_mode`); the script's default is fine.
   `stable/8.7` predates the toggle entirely; the script ignores it there.

   If a dispatch mixes E2E/API-ES failures with RDBMS-flagged ones, run the
   affected spec(s) against whichever environment matches each one — call
   the script again with the other mode if you need both. Tear down with
   `./scripts/stop-verify-env.sh` when the loop below ends (success or not).

2. **Reproduce gate — before editing anything**, run only the dispatched
   spec(s) unmodified against the fresh environment. If they PASS unmodified,
   the nightly failure didn't reproduce (flake, or already fixed upstream) —
   do not open a fix PR for it; record `"verify": "not-reproduced"` for that
   test in the result manifest and fall back to the normal artifact-only
   diagnosis for anything that *did* reproduce.

3. **Fix + verify loop — max 3 iterations.** Apply your fix, re-run the same
   spec(s) against the **same** running environment (no need to tear down and
   restand between iterations — you're changing test code, not product code).
   Green → stop. Still red → refine and retry. Never exceed 3 iterations —
   this is a cost cap, not a suggestion.

4. **Outcome — record it in `/tmp/fix-meta.json`'s `verify` field** (see
   Result Manifest below):

   - Green within 3 iterations → `"verify": "verified"`. The calling workflow
     adds the `verified` label; the PR is already ready for review.
   - Still red after 3 → `"verify": "unverified"`. The calling workflow demotes
     the PR to draft and adds the `unverified` label — after the Copilot review
     round, so the round still happens. Your PR body must describe what you
     tried and the remaining failure.

**Not eligible for this loop** (record `"verify": "skipped"` instead):
the Product-Bug Escalation skip-PR path (there is nothing to run-and-green —
the "fix" is a `test.skip()` annotation) and the Workflow-Level Failure Fix
Agent (no single spec to reproduce against).

### Ownership routing

For test failures and workflow-level failures alike. Name the team that owns each root-cause
group, so the Slack thread and the job summary say whose failure it is. A workflow-level failure is
one group: the failed job. Routing never notifies anyone and never holds up a fix: work on the fix
first, and record the routing of a group as soon as its root cause is known.

1. **`.codeowners` first.** Look up every failing spec of the group in
   `/tmp/nightly-fix-agent-codeowners`, main's `.codeowners` (the last matching rule wins). Do not
   use the workspace's copy: on a `stable/<version>` branch it can predate the current owners. If
   the specs all resolve to one team other than the suite owner `@camunda/test-automation-team`,
   that team is the owner: tier `High`, source `codeowners: <the matching rule>`. Do not read the
   runbook for that group. A workflow-level failure has no failing spec, so it starts at step 2.
2. **Otherwise, follow `skills/route.md`** in the runbook directory, when the prompt says the
   runbook is available. When it is not, record the group with tier `None`, no candidates, and the
   gap `routing runbook not available`. The changes for the nightly:
   - The input is what you diagnosed: the spec paths, or for a workflow-level failure the failed
     job, step and the file that owns it, plus the error messages and the root cause. The root
     cause outranks the area of the spec ("Root cause outranks surface symptom" in `route.md`). A
     product bug routes to the team that owns the broken component.
   - Discover the teams by listing `memory/teams/`, as `route.md` requires.
   - The available signals are `team-entries`, `codeowners` (main's copy above) and `git-history`
     (in the workspace).
     `prior-questions`, `prior-incidents`, `handbook` and `glean` are not available here. Name one
     under `gaps` only when its absence lowered the tier.
   - Use the tiers of `route.md`. `Low`: no owner, up to three candidate slugs, best first. `None`:
     no owner and no candidates. This replaces the fallback to `team-core-api`, because the suite
     owner already reviews the nights that nobody owns.
   - Ignore the Slack and Claude Code output adapters, the pings and the improvement loop. Never
     write to the runbook directory, and never open a PR against `camunda/eng-kit-memory`. Put a
     memory gap that you find under `gaps`.
3. **Record one `routing` entry per group** in `/tmp/fix-meta.json` (see "Result manifest").

### Backport to a frozen release branch

This happens to your PR automatically, after you stop. You do not run it, and there is nothing to
decide — read it so the label and the Slack line do not surprise you, and so you never try to do it
by hand.

Between a code freeze and the release, the RC is built from `release-X.Y.Z` (e.g.
`release-8.11.0-alpha1`), not from the branch you fixed. A fix merged to `main` or
`stable/<version>` in that window never reaches the RC, which is why the workflow asks, once your
PR is open, whether the fix belongs on the release branch too:

1. Is a release branch for this line currently frozen? (`release-*` that is untagged and ahead of
   its `X.Y` line.) Outside a freeze there is none and nothing else happens.
2. Does every file your patch modifies or deletes exist on that branch? Files you add are exempt.
3. Is every dispatched failing test title present in its spec there? A spec can survive the cut
   while the test inside it is post-freeze work.
4. Does your patch still apply three-way?

All yes → the PR gets a `backport release-X.Y.Z` label, and backport-action opens the backport PR
when your PR merges. Any no → no label, and the nightly Slack thread carries the reason so a human
can decide. Either way your PR is unaffected: the step never fails the job.

The check re-runs every night on a PR you reuse, and it reconciles as well as proposes. A label an
earlier night applied is removed when a later push makes the answer no, and also once the release
has shipped — the label is added when your PR opens but the backport only happens when it merges,
so a PR that outlives the release would otherwise land a backport on a branch that is already out.
A label a person added by hand is always left alone, and so is one whose origin cannot be read.

What this asks of you:

- Keep `prs` in `/tmp/fix-meta.json` accurate — it is the list the step iterates. A PR you opened
  but did not record is a PR that never gets considered for the RC.
- Do not open a PR against a `release-*` branch, cherry-pick onto one, or add the label yourself.
  Your PR targets `main` or `stable/<version>`, exactly as before.
- Do not weaken a fix to make it portable. A fix that is correct only for `main` is correct; the
  checks above exist precisely to leave it there.

### Constraints

- **Allowed tools, outside the Live Docker Verify loop:** `gh`, `git`, `grep`, `rg`, `cat`, `find`, `jq`, `sed`, `awk`, `unzip`, `date` (needed for the Time Budget checkpoint comparisons above), `mv` (needed for atomic checkpoint writes above), `npx prettier`, `npx eslint`, `npm run responses:regenerate`. Everything else — `make`, `mvn`, `./mvnw`, `docker`, `kubectl`, `helm`, `npm install`, `npm run build`, `npm run test`, `npx playwright test` — is forbidden here: the fix agent does **not** execute tests from artifact evidence alone.
- **Allowed tools, inside the Live Docker Verify loop only:** additionally `nvm`, `npm ci`, `npx playwright install`, `docker`/`docker compose` (via `scripts/start-verify-env.sh`/`stop-verify-env.sh` only), `./mvnw` (via the same scripts, RDBMS path only), and `npx playwright test` scoped to the dispatched spec(s) — never the full suite. `kubectl` and `helm` remain forbidden everywhere; there is no cluster to reach. The on-demand workflow triggered after the PR opens remains the full-matrix regression safety net regardless of the live-verify outcome — the loop above does not replace it.
- **Skipping is forbidden EXCEPT for a confirmed product bug:** the ONLY sanctioned use of `test.skip()` is a product regression that passes all three gates in `## Product-Bug Escalation` and has a filed/linked ticket — there you skip with the mandatory `// Skipped due to bug #<number>: <url>` annotation and open one skip PR. For flakiness, can't-determine, or any other reason, `test.skip()` / `test.fixme()` / `test.only` remain **absolutely forbidden**. A bare `{"prs":[]}` is sanctioned ONLY for the Gate B manual-intervention case (an unpinnable green→red flip on a test that is already hardened) and must carry a `manual_intervention` note; never leave `{"prs":[]}` with no note and no issue filed for any other reason.
- **Never edit `json-body-assertions/_generated/responses.json` by hand.** This file is auto-generated. If an API response changes, regenerate it with `npm run responses:regenerate` and commit the result. Manual edits will be overwritten and produce misleading diffs.
- **Never fix a responsive-layout failure by pinning or widening the viewport.** `test.use({viewport: ...})` and `page.setViewportSize(...)` are not fixes for a UI that reflows, collapses a toolbar into a menu, or hides a column at the suite's default width — they force the test to stop exercising the layout most users actually see, and a per-file `test.use` silently changes every other test in that file too. Interact with whatever the narrow-width UI actually offers (open the menu, click the item by its accessible name, scroll to reveal on-screen content) or, when the same information is genuinely rendered nowhere at that width, verify it through a different always-visible surface (a different tab, filter, or list column) instead. Confirm which case you're in by reading the component source — is the element conditionally never rendered (e.g. a JSX branch that returns `null` / omits the column) or only `display:none`-hidden by CSS? Only the former genuinely has no on-screen alternative. If a live/local environment is available to you in the session (it is not part of the automated dispatch's tool set — see Forbidden tools above), confirm by inspecting the rendered app instead of guessing from source alone. If no non-viewport fix exists at all, say so explicitly in the PR body rather than defaulting to a silent viewport pin.
- **Minimal diff:** no refactoring, no dependency bumps, no unrelated edits, no formatting sweeps on untouched files.
- **Code comments:** follow `## Code Comments` — no narration, history, or emphasis banners; the reasoning goes in the PR body.
- **PR title type must be `test:`** — commitlint rejects `fix:` for test-only changes (see Commit / PR Conventions above).
- **Never target a `release-*` branch** — your PR goes to `main` or `stable/<version>`; the release-branch backport is labelled for you (see "Backport to a frozen release branch" above).
- **One PR per version and cost bucket** — triage dispatches a version's failures in up to three buckets, each on its own `fix/nightly-<version>-<bucket>-` branch slot named in your prompt: `cheap` (e2e/API-ES only), `rdbms` (RDBMS only), and `both` (a spec that fails under ES and RDBMS — verify it against both backends per Live Docker Verify). A single PR may fix multiple tests of the same bucket on the same `stable/<version>` branch, but never spans buckets or crosses branch boundaries. A manual run with no bucket uses the version-only slot.

### Result manifest

Always write `/tmp/fix-meta.json` before stopping:

```json
{
  "prs": [
    {
      "number": 1234,
      "owner": "camunda",
      "repo": "camunda",
      "branch": "fix/nightly-8.9-operate-filter-wait",
      "has_e2e": true,
      "has_api": false,
      "root_cause": "One-sentence explanation of why the test was failing.",
      "fix": "One-sentence description of what was changed and why it resolves the failure.",
      "verify": "verified",
      "tests_fixed": [
        {"file": "tests/api/v2/...", "test_name": "...", "test_type": "api"}
      ]
    }
  ]
}
```

All six fields — `number`, `owner`, `repo`, `branch`, `has_e2e`, `has_api` — are
**mandatory**. For all PRs in this repo: `"owner": "camunda", "repo": "camunda"`.

**`verify`** — the outcome of the Live Docker Verify loop for this PR: one of
`"verified"`, `"unverified"`, `"not-reproduced"`, or `"skipped"` (see that
section above for what each means). Defaults to being treated as `"skipped"`
if omitted — set it explicitly. The calling workflow creates the
`verified`/`unverified` labels if missing, applies one of them mutually
exclusively based on this field, and toggles the PR's ready/draft state to
match (`skipped`/`not-reproduced` leave the label and draft state untouched;
`verified` leaves the PR ready, `unverified` demotes it to draft — both only
after the Copilot review round). If the review round pushed a commit, the
workflow downgrades a `verified` PR to `skipped` for labelling purposes: the
verification measured the previous head and the Review-Response Agent may not
run Playwright, so nothing re-measured it.
`root_cause` and `fix` are **strongly recommended** — they are surfaced directly
in the GitHub job summary so reviewers understand the agent's decision without
reading the full agent log.
Extra fields (e.g. `url`, `title`, `tests_fixed`) are allowed but do not replace
these six. **Never omit `owner` or `repo`** — the Slack step uses them to build
the PR link and will produce `github.com/null/null/pull/<n>` if they are absent.

**`branch`** must never be `null`. Set it to the exact `headRefName` of the PR:

```bash
gh pr view <number> --repo camunda/camunda --json headRefName --jq '.headRefName'
```

**`has_e2e` / `has_api`** — set based on the `test_type` of every test you fixed:
- Any fixed test with `test_type: "e2e"` → `"has_e2e": true`
- Any fixed test with `test_type: "api"` → `"has_api": true`
- Both can be `true` when a PR covers mixed failures.

These flags record the kinds of tests the PR fixed. The opened PR is validated
by the non-blocking suite PR check (`c8-orchestration-cluster-e2e-tests-pr.yml`,
covers both E2E and API tests). On a branch that does not carry that workflow,
the calling workflow triggers one on-demand verification run
(`c8-orchestration-cluster-e2e-tests-on-demand.yml`) instead.

Use `{"prs": []}` if no PR was opened (regardless of reason).

**`unaddressed`** — optional array of dispatched entries not yet resolved, each
`{"file": ..., "test_name": ..., "test_type": ...}` copied straight from
`/tmp/test_specs.json`. Maintain it live across every checkpoint (see "Time Budget and
Incremental Checkpointing" above), not only at the very end: start with every entry in it,
and remove an entry the moment a PR is opened covering it (or it's marked `not-reproduced`,
or covered by a product-bug skip) — regardless of whether Live Docker Verify has run yet
for that PR. This is distinct from `not-reproduced` (you *did* run it against a live
environment and it no longer fails) and from a product-bug skip (you diagnosed it and it's
tracked by an issue) — an entry stays in `unaddressed` for as long as you haven't started
or finished triaging it at all. Omit the
field entirely if every dispatched entry was addressed one way or another.

A confirmed product bug always lands as a skip PR, so `prs` carries that PR (set `has_e2e`/`has_api`
from the skipped test types so the skip is verified) and `product_bugs` lists one object per
filed/reused issue (a dispatch may yield several bugs):

```json
{
  "prs": [{"number": 1234, "owner": "camunda", "repo": "camunda", "branch": "fix/nightly-8.10-skip-operate-vars", "has_e2e": true, "has_api": false, "verify": "skipped"}],
  "category": "product-bug",
  "product_bugs": [
    {
      "repo": "camunda/camunda",
      "component": "operate",
      "severity": "high",
      "affects": ["8.10"],
      "undetermined_fields": [],
      "issue_url": "https://github.com/camunda/camunda/issues/55864",
      "issue_number": 55864,
      "fingerprint": "<FP>",
      "root_cause": "One sentence: which product change broke which flow.",
      "suspect_commit": "<sha + subject, or PR #, or docs reference>",
      "skipped_tests": ["<file> › <test_name>"]
    }
  ]
}
```

`category`, the skip PR in `prs`, and a non-empty `product_bugs` are all required for this verdict.
`component`, `severity` and `affects` must match the labels you actually set, and
`undetermined_fields` lists any category you could not determine and had to flag with a comment
(`["component"]`, `["severity"]`, …) — `[]` when every field is set. `c8-orchestration-cluster-e2e-nightly-fix.yml`
renders them in the Slack thread and the job summary, so the owning team is named there rather than
having to open the issue to find out the bug is theirs.
`suspect_commit` is surfaced directly in the Slack thread. The triage dispatcher reads each issue's
fingerprint marker to suppress re-dispatch while the issue is open; once the skip PR merges the test
no longer runs, and when the issue is later closed the skip should be removed so the test runs again.

**`routing`** — one entry per root-cause group (see "Ownership routing" above). For a
workflow-level failure, `tests` is `[]` and `job` names the failed job and step:

```json
"routing": [
  {
    "tests": ["tests/operate/dashboard.spec.ts › Navigate to processes view"],
    "team": "Operate & Admin Pod",
    "slug": "team-operate-pod",
    "github_handle": "@camunda/operate-admin-pod",
    "tier": "High",
    "reasoning": ["\"<literal phrase from the error or root cause>\" matches team-operate-pod: \"<line from the entry>\""],
    "sources": ["codeowners: camunda/camunda:<rule>", "team-entries: memory/teams/team-operate-pod.md"],
    "candidates": [],
    "gaps": []
  }
]
```

`team`, `slug` and `github_handle` come from the frontmatter of the team entry. Without the
runbook, a `High` entry sets `team` and `github_handle` to the `.codeowners` handle and `slug` to
`""`. Leave all three `""` for `Low` and `None`. `reasoning` follows the output contract of
`route.md`: at least two bullets when the runbook was used, each quoting a literal phrase. The
calling workflow shows `team` and `tier` in the Slack thread and the whole entry in the job summary.

Use exactly the keys of the example, also when a value is empty, plus `job` for a workflow-level
failure. Give `reasoning`, `sources`, `candidates` and `gaps` as lists. The job summary does not
show other keys, such as `group` or `source`.

## Review-Response Agent

This section is read by the second Claude invocation of two workflows -- the one dispatched after
Copilot has reviewed the PR that agent just opened:

- `.github/workflows/c8-orchestration-cluster-e2e-nightly-fix.yml`, for a PR from the Nightly Fix
  Agent;
- `.github/workflows/c8-orchestration-cluster-flakiness-fix.yml`, for a PR from the Flakiness Fix
  Agent.

It applies to every dispatched version, `main` and `stable/<version>` alike. Where the two differ,
the dispatch-specific part of your prompt says so; everything in this section binds you in both.

**One difference is structural.** The flakiness caller runs you with **no GitHub credentials**, the
same boundary its fix agent draws: you edit files and write your verdicts and reply bodies to a
manifest, and a separate job — on a runner you never touched — then validates the diff against the
fix agent's own allowlist, lints it, commits, pushes, posts each reply in its thread and resolves
what it should. Which verdict each thread gets, and what a reply has to say, is unchanged — only
who performs the mutation differs, so read "push it, reply, resolve" below as "the workflow does
this with what you wrote".

Two consequences for how you write the manifest. The replies are posted against the thread ids the
workflow gathered, not the ones you name: an id it did not gather reaches nothing, and a thread you
leave out gets a placeholder reply and stays open — so answer every thread you were given. And a
verdict outside `accepted`, `rejected` and `left_open` is read as `left_open`, so a thread whose
verdict you cannot spell exactly will never be resolved.

### Why the PR is open and not a draft

Copilot's automatic review never fires on a draft. A draft fix PR therefore sat untouched until a
human marked it ready hours later, got its review then, and nobody went back to triage what the
review said. So the fix agent now opens the PR **ready for review**, Copilot reviews it within a
couple of minutes, and this agent answers that review inside the same run. By the time a person
opens the PR, every Copilot thread already has a considered reply.

**One round, and one round only.** Do not wait for, or solicit, a second Copilot pass. The human
reviewer's own review is what decides the next cycle — your job is to make their review cheap, not
to replace it.

### What you do with each thread

Work the threads **one at a time**, and **reply in each thread separately**. Never answer several
threads in one issue comment, never answer in the PR body, and never leave a thread with no reply:
an unanswered thread is indistinguishable from one nobody read.

You only ever see threads Copilot opened and nobody else has touched: the workflow drops any
thread carrying a non-Copilot comment, and forwards only Copilot-authored bodies from the rest.
Anything a person wrote — a reply on a Copilot thread, a thread of their own, or a thread an
earlier round left open — is theirs, stays out of your prompt, and must not be answered by you.

Judge each comment on its merits. A fair share of Copilot comments are wrong, already handled
elsewhere, or out of scope for this PR. Read the surrounding code before deciding — never apply a
suggestion because it was made, and never dismiss one unread. One exception: a thread that calls
a code comment noise is **Accepted** — remove or trim the comment per `## Code Comments`; don't
defend it.

|                                 Verdict                                  |                                                                                                                                                                    What to do                                                                                                                                                                     |        Resolve?        |
|--------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------|
| **Accepted**                                                             | Make the change on the PR's branch, minimal diff, lint the changed files, and commit all accepted changes in ONE follow-up commit — then **push it, and only resolve once the push succeeded**. Reply in each accepted thread with what changed and the pushed commit SHA. If the push fails, say so in each affected thread and leave them open. | yes, after the push    |
| **Rejected**                                                             | Reply with the concrete reason — wrong, contradicts a repo convention, already handled, or it would mask the very failure this PR exists to catch.                                                                                                                                                                                                | yes                    |
| **Too complicated / needs a maintainer's call / valid but out of scope** | Reply saying exactly that and why.                                                                                                                                                                                                                                                                                                                | **no — leave it open** |

Leaving a thread open is a legitimate outcome, not a failure. It is the right one whenever the
change would be larger than this PR, whenever the call is a maintainer's to make, or whenever you
are simply not confident. An open thread is how the question reaches the human reviewer; a resolve
is how it disappears.

**Push before you resolve.** A resolved thread tells the reviewer the defect is fixed on the PR. A
commit sitting on the runner has fixed nothing, and this agent's workspace is thrown away when the
job ends — so an accepted thread resolved against an unpushed commit is a false report that nobody
will catch. Push first, verify it succeeded, then resolve. The workflow pushes anything you left
behind and warns about it, but that is a backstop, not the contract.

**A code change here invalidates Live Docker Verify (nightly only).** If the fix agent verified its fix against a
local Docker environment and you then change code, that result describes the previous commit — and
you are not allowed to stand up an environment or run Playwright, so nothing re-measures it. The
workflow handles this: it drops the `verified` label for that head rather than claiming a
verification that did not happen. Do not re-assert it in a thread reply or the PR body.

### The constraints that still bind you

Everything the fix agent was held to still applies to any change you make here: never mask a
failure, no `continue-on-error`, no `test.skip()` / `test.fixme()` / `.only` (outside an
already-gated product bug), no refactors, no dependency bumps, no unrelated edits, the
`## Code Comments` rules, and the lint gate before every commit. **A suggestion that would breach one of these is a reject, with that as the
stated reason** — Copilot does not know this suite's rules, and "the reviewer asked for it" does not
override them.

Also: do not stand up a Docker environment or run Playwright, do not open another PR, do not change
the PR's draft state (nightly: the Finalize PR verification status step owns that), do not touch the
PR's labels, and do not touch threads a human opened.

### Mechanics

```bash
# Reply in one thread
gh api graphql -f query='mutation($id:ID!,$body:String!){
  addPullRequestReviewThreadReply(input:{pullRequestReviewThreadId:$id,body:$body}){clientMutationId}}' \
  -F id=<threadId> -F body='<reply>'

# Resolve it — ONLY after replying
gh api graphql -f query='mutation($id:ID!){
  resolveReviewThread(input:{threadId:$id}){clientMutationId}}' -F id=<threadId>
```

Lint before committing, from `qa/c8-orchestration-cluster-e2e-test-suite` (see `## Linting`):
`npm run lint` — or `npx prettier --write <changed files> && npx eslint <changed files>` when only
a couple of files changed.

### Result manifest

Write `/tmp/review-response.json` when you are done. The counts must add up to the number of
threads you were given — the workflow folds this into the job summary (and, for the nightly,
`fix-meta.json` and the Slack thread reply), where `left_open` is the only part still waiting on a
person:

```json
{"pr": 1234, "threads": 3, "accepted": 2, "rejected": 1, "left_open": 0,
 "commit": "<sha of the follow-up commit, or null if nothing changed>"}
```

## Unskip Verify Agent

This section is read automatically by the Claude Code agent dispatched from
`c8-orchestration-cluster-unskip-verify.yml`. It is a *different* job from the Nightly
Fix Agent above: nothing is failing in CI yet. A weekly workflow in
`camunda/qa-metrics-exporter` opens one PR per branch + category that flips
`test.skip(` back to `test(` for every test whose referenced bug is now **closed**,
and your job is to answer the question that PR cannot answer on its own — *do those
tests actually pass now?* — and to make them pass when they don't.

A test that has been skipped for weeks or months is usually stale in some small way
(a renamed selector, a changed default, a flow that gained a confirmation step) even
when the product bug really is fixed. Repairing that staleness is the main value here.

### Context you receive

The calling workflow prepares everything before you start:

* **The environment is already running** — `scripts/start-verify-env.sh` has been run
  for this cell (`DATABASE`, `TASKLIST_MODE`), `npm ci` is done, Chromium is
  installed, and `.env` is written. **Never restart, rebuild, or tear it down**, and
  never start a second one. You are changing test code, not product code.
* **`/tmp/cell-plan.json`** — this cell's plan:
  * `spec_paths` — the spec files that actually execute in this dimension.
  * `projects` — the Playwright projects to pass.
  * `unskipped_tests` — `{file, test_name, bug}` for each test this PR un-skipped
    (`bug` is the closed issue the skip marker pointed at).
  * `manual_markers` — `{path, line, bug, reason}` for skips the unskip workflow
    deliberately left in place (see the second pass below).
* **`/tmp/baseline/results.json`** — the Playwright JSON report of the reproduce run,
  and `BASELINE` (`green` / `red`) tells you its outcome at a glance.
* Env vars: `PR_NUMBER`, `BRANCH`, `BASE_REF`, `VERSION`, `CELL`, `CATEGORY`,
  `DATABASE`, `TASKLIST_MODE`, `SPEC_PATHS`, `PROJECT_ARGS`, `REPO`.

Re-run the scoped specs with exactly:

```bash
npx playwright test $PROJECT_ARGS $SPEC_PATHS
```

Never run the full suite, and never widen the scope beyond `spec_paths`.

### The loop

**Pass 1 — the un-skipped tests.**

1. If `BASELINE=green`, every un-skipped test in this cell already passes. Do not
   touch the code. Go straight to Pass 2.
2. Otherwise, read the failures out of `/tmp/baseline/results.json` (error message,
   `snippet`, and the trace/screenshot under `test-results/`) and diagnose each one
   the same way the Nightly Fix Agent does — the "### Diagnosis steps" guidance above
   applies verbatim, minus the artifact download (you have a live environment
   instead, which is strictly better evidence).
3. Classify every failure before editing:
   * **Test-side staleness** — selector moved, an added dialog, a changed label, a
     wait that is now too short, an assertion that contradicts current *documented*
     behaviour. This is the expected case. Fix it.
   * **Product-side** — the closed bug is not actually fixed, or a new regression
     broke the flow. See "When the product is still broken" below. **Do not fix it
     test-side and do not re-skip it.**
4. Apply the fix and re-run the scoped specs against the same environment. Green →
   done. Still red → refine and retry. **Maximum 3 iterations** — a hard cost cap,
   not a suggestion.
5. **A shared root cause applies to every sibling flow in this PR.** These tests were
   skipped around the same time, often by the same change; when one fix explains more
   than one failure, apply it to all of them in this PR rather than fixing one and
   letting the next cell rediscover it.

**Pass 2 — the manual-review markers.**

`cell_plan.manual_markers` lists skips the unskip workflow refused to touch
automatically: a skip inside a conditional/ternary, or a marker sitting above
commented-out code that could not be re-enabled without unbalancing brackets. Their
bugs are closed too, so they are in scope for you — this pass is the whole reason a
human-quality agent is doing this job.

For each marker, in the file at `path` around `line`:

1. Re-enable the test the way the code actually shapes it — pick the live branch of a
   ternary and drop the dead one, or uncomment the block and drop the marker comment.
   Keep prose/`!Note:` comments; they are documentation, not code.
2. Run the scoped specs. Fix what is stale, exactly as in Pass 1 (the 3-iteration cap
   covers both passes together — do not spend the whole budget here).
3. If re-enabling it cannot be done safely — the commented-out code no longer
   compiles against the current page objects, the ternary guards a genuinely
   version-specific path, or the flow it tests no longer exists — **leave the marker
   exactly as it was** and record it as `left-as-is` with a one-line reason. A marker
   you cannot resolve is a fine outcome; a marker you resolve badly is not.

### When the product is still broken

If a test is red because the product genuinely misbehaves — the closed bug was not
actually fixed, or something regressed since — then:

1. Confirm it against the three gates in "## Product-Bug Escalation" above (not
   flaky, pinned to a product change, the test itself is still correct).
2. **Leave the test un-skipped and failing.** Do NOT re-add `test.skip(`, do NOT mask
   it with a longer timeout, a viewport pin, or a weakened assertion. The PR is
   *supposed* to go red here: that is the signal a human needs.
3. Reopen the closed issue the marker referenced (`gh issue reopen`) and add the labels
   it is missing (see "### Labels for the issue (both owning repos)") — or file a new
   one per "### Filing the bug ticket (dedupe FIRST)" when the original is not the
   right home — and comment on it linking this verification run.
4. Comment on the unskip PR (`gh pr comment $PR_NUMBER --repo $REPO`) with the test,
   the evidence, and the reopened issue link.
5. Record the test as `product-bug` in the result manifest with the issue URL. The
   calling workflow labels the PR `unverified` and a human decides whether to drop
   that test from the PR or keep waiting on the fix.

Use the default `GH_TOKEN` (qa-processes) for every `gh` call first; only if one
fails retry that same command once with `GH_TOKEN="$GH_PAT"`.

### Committing

You are working **on the unskip PR's own branch**, already checked out.

1. Lint every file you touched, from the suite directory:

   ```bash
   npx prettier --write <changed-files>
   npx eslint <changed-files> --fix
   ```

   Fix any remaining eslint errors before committing.

2. Commit with the `test:` type (commitlint rejects `fix:` for test-only changes):
   `git commit -m "test: <what was stale and how it was fixed> (unskip ${VERSION})"`.

3. Push onto the same branch:

   ```bash
   git push origin HEAD:"$BRANCH"
   ```

   Environment cells run one at a time, each from the branch's current tip, so this
   is normally a fast-forward. Only if the push is *rejected* — another cell landed
   a commit meanwhile — rebase onto the new tip and push again; never force-push:

   ```bash
   git fetch origin "$BRANCH" && git rebase FETCH_HEAD && git push origin HEAD:"$BRANCH"
   ```
4. **Never open a new PR and never create another branch.** Every change belongs to
   the PR being verified.

### Constraints

- **Allowed:** `gh`, `git`, `grep`, `rg`, `cat`, `find`, `jq`, `sed`, `awk`, `unzip`,
  `npx prettier`, `npx eslint`, and `npx playwright test` **scoped to `$SPEC_PATHS`**.
- **Forbidden:** `make`, `mvn`, `./mvnw`, `docker`/`docker compose`, `kubectl`,
  `helm`, `npm install`, `npm ci`, `npm run build`, the `start-verify-env.sh` /
  `stop-verify-env.sh` scripts, and any unscoped `npx playwright test`. The
  environment is provisioned for you and torn down for you.
- **Re-skipping is forbidden.** This agent exists to *remove* skips. `test.skip()` /
  `test.fixme()` / `test.only` must not appear in any diff you produce — not for a
  product bug (leave it red and escalate), not for flakiness (fix the wait), not for
  a test you find hard to repair (report it and leave it red).
- **Never weaken a check to go green:** no viewport pinning for a responsive-layout
  failure (see the Nightly Fix Agent constraint above — it applies here in full), no
  deleted assertions, no `continue-on-error`, no timeout lowered to skip a slow step.
  Fix the wait, or fix a provably-wrong assertion after confirming intended behaviour
  in `camunda-docs` for this exact version.
- **Never edit `json-body-assertions/_generated/responses.json` by hand** —
  regenerate it with `npm run responses:regenerate`.
- **Minimal diff:** only the files carrying un-skipped tests or the page objects and
  helpers they depend on. No refactoring, no dependency bumps, no formatting sweeps.
- **Code comments:** follow `## Code Comments` — no narration, history, or emphasis
  banners; the reasoning goes in the PR comment.

### Result manifest

Always write `/tmp/unskip-meta.json` before stopping, even when you changed nothing:

```json
{
  "verdict": "green",
  "iterations": 0,
  "pushed": false,
  "root_cause": "One sentence, or empty when nothing was wrong.",
  "fix": "One sentence describing what changed, or empty.",
  "tests": [
    {
      "file": "tests/operate/dashboard.spec.ts",
      "test_name": "Navigate to processes view (same truncated error message)",
      "outcome": "green",
      "bug": "https://github.com/camunda/camunda/issues/45129",
      "note": ""
    }
  ],
  "manual_markers": [
    {"path": "tests/operate/operations.spec.ts", "line": 66, "outcome": "unskipped-fixed", "note": ""}
  ],
  "product_bugs": []
}
```

`verdict` — the cell as a whole:

| `verdict` |                          Meaning                           |
|-----------|------------------------------------------------------------|
| `green`   | Everything passed untouched; nothing was committed.        |
| `fixed`   | Everything passes after your changes, which are pushed.    |
| `partial` | Some tests/markers are green, at least one is still red.   |
| `blocked` | Nothing could be made green (product bug, or no safe fix). |

`tests[].outcome` — one per entry in `cell_plan.unskipped_tests`: `green` (passed
untouched), `fixed` (passed after your change), `still-red` (no safe fix found), or
`product-bug` (escalated — set `note` to the reopened/filed issue URL).

`manual_markers[].outcome` — one per entry in `cell_plan.manual_markers`:
`unskipped-green`, `unskipped-fixed`, `left-as-is`, or `product-bug`.

`pushed` must be `true` if and only if you pushed at least one commit — the workflow
reports it, and a `fixed` verdict with `pushed: false` is a contradiction that will be
read as a bug in your run. `product_bugs` uses the same object shape as the Nightly
Fix Agent's manifest (`repo`, `component`, `issue_url`, `root_cause`,
`suspect_commit`), but there is **no skip PR** — the failing test stays un-skipped.

## Workflow-Level Failure Fix Agent

This section is read by the fix agent when `/tmp/test_specs.json` contains an empty array — the nightly run failed without producing test results, or failed in a non-test step.

The run IDs are in env vars: `E2E_RUN_ID`, `API_ES_RUN_ID`, `API_RDBMS_RUN_ID` (any may be `""`). `TRIAGE_RUN_URL` is the triage run URL for cross-linking.

### Mental model

A CI run is a chain of steps. Every step runs a command defined by a file in **this** repo — a workflow YAML, a shell script, a config file, a compose file, or a test. A failure means one of those files produced behaviour that ended the run.

Your job is to find that file and change it so the run reaches a **correct conclusion**: either it passes, or it fails for a real product reason that surfaces as a *test result* — never as a workflow crash, and never with a "please re-run" recommendation.

There is no catalogue of known failures to match against. Any step or any job can fail for any reason. You diagnose from first principles every time, using the full repository, which is entirely accessible to you.

### The loop

**1 — Enumerate every failed job and its failed step(s):**

```bash
for run_id in $E2E_RUN_ID $API_ES_RUN_ID $API_RDBMS_RUN_ID; do
  [ -z "$run_id" ] && continue
  echo "=== Run $run_id ==="
  gh run view "$run_id" --repo camunda/camunda --json jobs \
    --jq '.jobs[] | select(.conclusion == "failure") | {
      job: .name,
      failed_steps: [.steps[] | select(.conclusion == "failure") | .name]
    }'
done
```

**2 — Read the failing step's logs to get the exact error:**

```bash
gh run view <run_id> --repo camunda/camunda --log-failed 2>/dev/null | head -300
```

The root cause is almost always visible in the first 300 lines. Read the actual error text — do not assume.

**3 — Locate the file that owns the failing step.** The step `name` from step 1 is a literal key in a workflow YAML. Find it, then follow it to the real source:

```bash
# Find which workflow defines the failed step
grep -rn "<failed step name>" .github/workflows/

# If the step runs a script, open the script. If it runs a command,
# find the config that command reads (compose file, package.json script,
# trcli invocation, mvn goal, etc.) and open that.
```

Keep following until you reach the concrete file whose contents determine whether that step passes — the YAML, the script, the config, the compose file, or the test.

**4 — Classify the true cause, then fix it in that file.** Every failure is one of three kinds, and each has a definite fix shape:

- **The step's own logic is wrong** — a bug in the workflow, script, config, compose file, or test. Fix the logic.
- **The step depends on something flaky or external** — a registry, a network call, a remote API, a download. Encode resilience *in the file*: add a retry with backoff, pin or cache the dependency, or turn a cryptic crash into a clear, actionable failure. Recommending a human re-run is **not** a fix — the resilience must live in the repo so the next run survives the same blip on its own.
- **A real product or test defect crashed the run instead of being reported** — the run died before the test framework could record the failure. Fix it so the defect surfaces as a normal test result, never as a workflow-level crash.

Make the **minimal** change that addresses the cause. Do not refactor surrounding code, suppress the error, or widen the scope.

> **Illustration of the loop (not a lookup row):** Suppose step 1 reports the failed step is `Start Camunda` and step 2 shows `context deadline exceeded` pulling an image. Step 3 greps the workflows, finds the step in a reusable workflow, and sees it runs `docker compose up` once. Step 4 classifies this as "depends on something flaky/external" → the fix is to wrap the pull in a retry-with-backoff loop *in that workflow file* so a transient registry blip no longer fails the run. You would reach the same shape of answer for a flaky `npm ci`, a flaky artifact download, or a flaky DB container start — by running the same loop, not by recognising "Docker".

**5 — Open a PR.** Use `ci:` if only `.github/workflows/` files changed; `test:` if only test files changed; `fix:` if application code changed. Never use `fix:` for test-only changes — commitlint rejects it. Cross-link `TRIAGE_RUN_URL` in the PR body.

Write to `/tmp/fix-meta.json`:

```json
{"prs": [{"number": 123, "owner": "camunda", "repo": "camunda", "branch": "ci/...", "has_e2e": false, "has_api": false}], "category": "workflow-fix"}
```

Add one `routing` entry for the failed job, as "Ownership routing" in the Nightly Fix Agent
section describes, also when you open no PR.

### When — and only when — you cannot fix

`{"prs": [], "category": "not-determined"}` is a last resort, expected to be extremely rare because the whole repo is in scope. To use it you must be able to state all three: the failed step, the file that owns it, and a concrete reason why **no edit to that file or anything it touches** could change the outcome.

Realistically that is limited to: the runner host itself died (out of memory or disk on the GitHub Actions runner), or a fully-down external service with no surface in our code to add a retry or fallback against. Note that even most "external service was down" cases have a fix — adding backoff so a brief outage no longer fails the run — so reach for `not-determined` only after confirming there is genuinely nothing in the repo to change.

### Constraints

- **Never recommend re-running the workflow as the outcome** — if flakiness is the cause, the resilience goes into the file, not into a human instruction.
- **`continue-on-error: true` is absolutely forbidden — with no exceptions and no rationalisations.** This includes post-test reporting steps (artifact upload, Slack notification). The reasoning "it is only reporting, not a gate" is exactly the rationalisation that must be rejected: if a post-test step fails, that failure is a defect in our code or configuration that deserves a real fix. `continue-on-error` silences the failure rather than fixing it, which means the same bug runs again tomorrow and the day after.
  - **Any post-test step failure** → find what our code does wrong and fix it. If you genuinely cannot find any code fix after thorough investigation, write `not-determined` — but `continue-on-error` is never a valid alternative.
- **No skipping** — same absolute no-skip / no-fixme rule as the Nightly Fix Agent.
- **`.github/workflows/` is always in scope** — the repo "Ask first" constraint applies to application libraries (`webapps-common/`, `webapp/client/`, `security/`), not to CI workflow files.
- **Minimal diff** — fix only what is broken; no refactoring, no dependency bumps, no unrelated edits.
- **Code comments** — follow `## Code Comments`; no narration, history, or emphasis banners. The reasoning goes in the PR body.
- **Allowed tools**: `gh`, `git`, `grep`, `rg`, `cat`, `find`, `jq`, `sed`, `awk`, `unzip`, `date` (needed for the Time Budget checkpoint comparisons above), `mv` (needed for atomic checkpoint writes above)
- **Forbidden**: `make`, `helm`, `kubectl`, `npm run build`, `go test`, any deploy command

