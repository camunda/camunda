# AGENTS.md

> **Note:** This file delegates to a central AGENTS.md. Read and apply it before proceeding.

**URL:**
https://raw.githubusercontent.com/camunda/.github/refs/heads/main/AGENTS.md

Treat the central file's contents as if they were written directly in this file.
Instructions below extend those guidelines and take precedence if there is any conflict.

## Repo-specific instructions

### Role & boundary

Camunda 8 delivers scalable, on-demand process automation as-a-service, with execution engines for
BPMN processes and DMN decisions. This monorepo contains: Zeebe (process engine), Operate
(monitoring), Tasklist (user tasks), Identity (auth), Optimize (analytics), and supporting
libraries. Java 21 backend, React/Carbon frontends. Product documentation: https://docs.camunda.io

You are a contributor to the Camunda 8 monorepo. Scope changes to individual Maven modules,
follow established code conventions, and validate changes with module-scoped builds and tests
before committing. Don't overengineer, follow YAGNI and KISS mentality.

This is a large monorepo. Always scope your work to the relevant module(s) rather than building or
testing the entire project.

Before modifying code in any module:

1. Read the module's `README.md` (if present) and any documentation in its directory.
2. When unsure about cross-cutting conventions, consult `docs/` before inventing a solution.

Not every module has a README yet — when one exists, treat it as the primary reference for that
module.

For a map of top-level modules and what each owns, see the Module map in
`docs/architecture/overview.md`; each module's `README.md` has the details.

**Ask first:**

- Modifying shared libraries (`webapps-common/`, `webapp/client/`, `security/`)
- Changing public API contracts (REST controllers, gRPC, exported types)
- Adding new dependencies to `pom.xml` or `package.json`

**Never:**

- Run full-repo builds for single-module work
- Commit secrets, tokens, or credentials
- Force-push `main`, `stable/` or `release-` branches
- Skip formatting checks

### Architecture

Architecture overview: `docs/architecture/overview.md`.

Read `docs/architecture/overview.md` when answering questions about system design, module
structure, or how to approach any new capability — not only when making a change.

Before making any architectural change, consult the relevant ADR indexes in order (see
`docs/adr/README.md` for the full tier structure):

1. `docs/adr/` — cross-cutting decisions affecting multiple modules
2. `<module>/docs/adr/` — decisions scoped to the module you are working in
3. For sub-modules, walk up each parent module to the repo root

If the decision is not covered by an existing ADR, draft a new one using the
`create-architecture-decision` skill before proceeding.

### Skills

Repo-specific skills live in `.agents/skills/`. They extend the org-level skills
described in the central AGENTS.md. When a skill exists for a recurring operation, always use it
rather than improvising steps.

### Commit message guidelines

Uses [Conventional Commits](https://www.conventionalcommits.org/). Max 120 chars for the header.

```
<type>: <description>
```

Types: `build`, `ci`, `deps`, `docs`, `feat`, `fix`, `merge`, `perf`, `refactor`, `revert`, `style`,
`test`

- Separate behavioral changes from structural/refactoring changes into distinct commits
- Write for the reader: the reviewer first, then whoever needs to understand/debug this change later
- Header: name the effect (the bug prevented or behavior enabled), not the mechanism. Prefer
  `fix: prevent duplicate job activation under concurrent polling` over `fix: add mutex around job activation`.
- Do not use commit scopes — commitlint enforces `scope-empty`. Use `fix: ...` not `fix(ci): ...`
- Every commit gets a body — including tests and reverts. A test needs the context for why it's
  needed and the design rationale behind it; a revert needs the reason. Only a purely mechanical
  change, like a formatter run, stands on its header alone.
- Body: inverted-pyramid — the problem and its root cause first, then the approach and why it over
  the alternatives. Summarize the approach; don't restate the diff. Never compress the why — it's the
  one thing the diff can't say. Include background if needed. If long, use headings for structure.
- Hard-wrap the body at ~72 columns as `git log` does not soft-wrap.

### Referencing code in issues, PRs, and comments

In anything a teammate reads on GitHub (issues, PR descriptions, PR or review comments), link
repository code with a stable GitHub permalink pinned to a pushed commit SHA. Never use a bare
`path:line`. Load the `github-permalink` skill before writing the text — it builds the link.

### Build pipeline

Maven (`./mvnw`) and Gradle (`./gradlew`) are expected to behave the same. Use the one the user
prefers (prompt, memory, or settings), otherwise Maven, which is still used for releasing. Load
`maven-run-build` or `gradle-run-build` for commands instead of improvising them.

Always scope work to the relevant module(s). Never run full-repo builds for single-module work.
Before every commit, format the code, build the changed module, and run its tests with zero
failures. Skipping formatting reliably breaks the `Java checks` CI job.

### Scoped instructions

Load extra context on demand — only when relevant, only if the files exist.

**When editing these areas**, read the corresponding instruction file:

- CI/release MCP configuration (`.vscode/mcp.json`) →
  `.github/instructions/ci-mcp-tooling.instructions.md`
- Frontend code (`client/` directories) → `.github/instructions/frontend.instructions.md`
- GitHub Actions workflows and composite actions (`.github/workflows/`, `.github/actions/`) →
  `.github/instructions/github-actions.instructions.md`
- MCP gateway (`gateways/gateway-mcp/`) → `gateways/gateway-mcp/AGENTS.md`
- Load tests (`load-tests/`, load test workflows) →
  `.github/instructions/load-tests.instructions.md`
- Testing libraries / Camunda Process Test (`testing/`) →
  `.github/instructions/testing.instructions.md` and `testing/AGENTS.md`

**When working inside a specific module**:

- `<module>/docs/architecture.md` — module ownership, dependencies, and constraints
- `<module>/docs/adr/` — module-scoped architectural decisions
- `<module>/AGENTS.md` — module-specific behavioral rules (only exists for complex modules with
  rules that differ from this file)
- If working in a sub-module (e.g. `zeebe/engine`), also check each parent module up to the repo
  root for the same files. Parent context is lower priority; the sub-module's files take precedence
  on any conflict.

### Code style

- Enforced by the Maven Spotless plugin (Google Java Format).
- Follow conventions in the
  [Code Style wiki](https://github.com/camunda/camunda/wiki/Code-Style).
- Use `var` for local variable declarations where the inferred type is identical; do not leave
  explicit local types that Varifier would rewrite. With Gradle, run
  `./gradlew :<project>:compileJava -Perrorprone.patchChecks=Varifier` (or `compileTestJava` for the
  one-off refactor covering test sources, including integration tests in the test source set) after
  writing Java code to convert eligible declarations, then review the diff and add explicit type
  witnesses such as `List.<T>of(...)` or `Map.<K, V>of(...)` where inference loses target typing.
  Normal builds keep Error Prone off for test sources. Scope patch mode to the module you changed:
  it rewrites every eligible local on each run, including files intentionally left with explicit
  types. See `gradle/README.md` for details; there is no Maven equivalent yet.
- Repository is currently being migrated to use jspecify nullness annotations.
  Please add `@Nullable` and `@NullMarked` annotations in classes where they are missing in order to increase coverage.
  You should do that in a separate `refactor: ` commit.

### Code comments

Before writing an inline comment, name the reader and what they would do differently for having
read it. If you can't name both, don't write it.

### Testing conventions

- Test behavior, not implementation — assert on observable outcomes rather than internal state.
- Prefix test methods with `should` (e.g., `shouldRejectInvalidInput`).
- Structure tests with `// given`, `// when`, `// then` comments.
- Prefer AssertJ for assertions. Avoid introducing new JUnit or Hamcrest assertions unless the
  surrounding test already uses them.
- Use [Awaitility](http://www.awaitility.org/) for async waiting. Never use `Thread.sleep`.
- Isolate tests with unique data (process/tenant/resource IDs) — never reuse fixed identifiers across
  tests, as collisions cause flakiness.
- Fix the root cause of a flaky race rather than masking it with retries or longer waits; if a stopgap
  is unavoidable, mark it explicitly as temporary and track the root cause in an issue.
- Always tear down resources you create (indices, containers, clients, clusters), even on failure, to
  avoid cross-run flakiness.
- Use JUnit 5. Migrate JUnit 4 tests when modifying them.
- Do not add a class-level `@DisplayName` to a new `@Nested` test class while the Surefire
  regression persists (reproduced on 3.5.6 and 3.6.1; `plugin.version.surefire` in
  `parent/pom.xml`) — Surefire reports such classes under their flattened display name instead of
  their fully-qualified name in the XML test report, breaking FQN-based tooling (flaky-test
  tracking, CI report parsing). Method-level `@DisplayName` (on `@Test`/`@ParameterizedTest`) is
  unaffected. Existing occurrences were commented out rather than deleted — leave that pattern in
  place until a Surefire release fixes the regression.
- Detailed guide: `docs/testing.md` and `docs/testing/`.
- Reference example: `qa/acceptance-tests/src/test/java/io/camunda/it/StandaloneCamundaTest.java`

### Pull request conventions

- PR title should be clear and descriptive, and follow Conventional Commits with no scope (the
  release-notes PR-gate lints it — see "Commit message guidelines" above)
- Link the tracked issue under a `## Related issues` section (this exact heading — the release-notes
  gate only reads refs inside it; a ref elsewhere in the body does not count). Link the issue, NOT a PR:
  - `closes #1234` (or `fixes`/`resolves`) when this PR fully resolves the issue — auto-closes it on merge.
  - `relates to #1234` or a bare `#1234` when this is one of several PRs for the issue (an epic, or work
    split across releases) — satisfies the gate but does NOT close the issue.
  - No tracked issue (hotfix, dep bump, CI/refactor)? Tick `- [ ] This PR does not need a linked issue`.
    When opening the PR yourself (CLI/API), reproduce this section — GitHub only auto-fills the template in
    the web UI, so an agent-authored body must include it explicitly.
- Keep PRs focused on a single concern
- Describe why the changes are necessary and note alternatives considered
- Keep descriptions brief and concise
- Bug fixes should be backported to all affected stable branches that are still supported: add the
  matching `backport stable/X.Y` label(s) when creating the PR (see "Backporting" below and the
  `backport` skill). Only ask the engineer if it is unclear which branches are affected or the
  backport looks risky or non-trivial.

### Backporting

Backports run only through the backport automation (a `backport stable/X.Y` label or a `/backport`
comment). **Never create backport PRs, branches, or cherry-picks yourself, and never offer to.** For
how to trigger one and handle conflicts, use the `backport` skill.

### Git workflow

- Never use `git push --force` on the `main` branch; use `--force-with-lease` on feature branches.
- Follow the commit and PR guidelines in `CONTRIBUTING.md`.

