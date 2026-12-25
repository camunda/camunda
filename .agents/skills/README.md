# .agents/skills/

Repo-specific agent skills for the Camunda monorepo. Skills are loaded automatically by
the harness from this directory.

Each skill lives in its own subdirectory and must contain a `SKILL.md` with a
frontmatter `name` and `description` that the harness uses to load it:

```
.agents/skills/
  my-skill/
    SKILL.md        ← required: frontmatter + instructions
    reference.md    ← optional: supporting reference material
```

Minimal `SKILL.md` structure:

```markdown
---
name: my-skill
description: One-line trigger description used by the harness to decide when to load this skill.
---

# My Skill

Instructions go here.
```

Skills here extend the org-level skills in the central
[camunda/.github AGENTS.md](https://github.com/camunda/.github/blob/main/AGENTS.md).
When a skill exists for a recurring operation, use it rather than improvising steps.

## Available skills

| Skill                          | Description                                                                                                    |
| ------------------------------ | -------------------------------------------------------------------------------------------------------------- |
| `analytics-exporter`           | Add a new event handler or metric to the analytics exporter (`zeebe/exporters/analytics-exporter/`)            |
| `babysit-pr`                   | Self-driving loop to shepherd one or more PRs (incl. backports) to merged: rerun flaky CI, enqueue, re-enqueue |
| `backport`                     | Trigger a backport via label or `/backport` comment and resolve conflicts on the bot's draft backport PR       |
| `bug-investigation`            | Investigate a triaged bug issue end to end: reproduce, root-cause, validate a fix, report on the issue         |
| `camunda-api-zod-schemas`      | Change or release `@camunda/camunda-api-zod-schemas`: fields, endpoints, modules, version trees, version bump  |
| `ci-flood-triage`              | Orient fast when a flood of CI incidents opens at once — find the shared pattern, flag outliers                |
| `ci-push-workflow-health`      | Analyze CI failure patterns for push-triggered workflow jobs on main and stable/\* branches                    |
| `ci-runner-utilization`        | Detect CI runner underutilization and give downsizing recommendations for cost savings                         |
| `ci-scheduled-workflow-health` | Generate an HTML health report for all scheduled GitHub Actions workflows                                      |
| `container-tests`              | When a test may use Docker, and how `@Tag("container")`/`dockerIt` work                                        |
| `create-issue`                 | Create a GitHub issue with the correct template, component label, and parent link                              |
| `design-system-migrator`       | Migrate OC webapp routes and components from Carbon to the Camunda design system                               |
| `engine-expert`                | Implement or fix capabilities in the Zeebe workflow engine (`zeebe/engine/`)                                   |
| `frontend-feature`             | Build non-Operate features in the orchestration cluster webapp                                                 |
| `frontend-docs-screenshots`    | Add, change, or run the Playwright tests that make the docs.camunda.io images for the OC webapp                |
| `frontend-integration-test`    | Write or debug Playwright-based integration, visual, and accessibility tests in the OC webapp                  |
| `frontend-unit-test`           | Write or debug Vitest browser-mode unit tests in the orchestration cluster webapp                              |
| `heap-dump-analysis`           | Analyze broker heap dumps (.hprof) with headless MAT: heap fill, owners per component and partition, no PII   |
| `maven-run-build`              | Compile, test, format, and package with `./mvnw`: module scoping, `-Dquickly`, single tests, pre-commit steps   |
| `mutation-testing`             | Run and scope PIT mutation tests on Distributed Systems code, read `mutations.xml`, judge survivors            |
| `load-test-gcp-logs`           | Fetch container, audit and node preemption logs of a load test namespace from Google Cloud Logging              |
| `new-k6-load-test`             | Add or extend a k6 load test in the `load-test-setup` chart (`load-tests/setup/charts/load-test-setup/k6/`)     |
| `noisy-neighbour-report`       | Per physical tenant report of a load test for the noisy neighbour work: load sharing, tenants served, latency, storage latency, export queue |
| `physical-tenants-load-test`   | Size and measure a physical tenants run: broker memory per partition, PG connections, offered load, broker counters |
| `github-permalink`             | Build a stable GitHub permalink to repo code lines for issues, PR descriptions, and review comments            |
| `gradle-build-parity`          | Edit, fix, or debug the Gradle build to match Maven behavior (deps, test-jars, optional deps)                  |
| `gradle-run-build`             | Compile, test, and package with `./gradlew`: single-test filters, `-Pquickly`, IT vs unit, gotchas            |
| `grafana-dashboards`           | Create or change Grafana dashboards in `monitor/grafana/`: UID, datasource, refresh, rows, PromQL, deployment   |
| `oc-api-design-review`         | Review OC REST API spec changes or endpoint design proposals against the REST API endpoint guidelines          |
| `operate-frontend`             | Operate frontend conventions for the OC webapp `src/operate/` pod                                              |
| `optimize-patch-release`       | Release an Optimize 8.6 or 8.7 patch: release branch, Zeebe/Identity bump, release workflow, GitHub release, next upgrade plan, merge-back PR |
| `reliability-review`           | Review client, gateway and configuration changes against the reliability review guidelines (advisory)          |
| `rt-ext-contribution-review`   | RT: assess a load test feature contributed by another team (verdict, ownership cost, asks for the author)      |
| `session-state`                | Persist and resume Claude Code session progress across restarts, `--resume`/`--continue`, and compaction        |
| `tasklist-frontend`            | Build or change Tasklist pod features in the OC webapp at `src/tasklist/`                                      |

## Adding a new skill

1. Create a new directory under `.agents/skills/` matching the skill name (lowercase, hyphens only).
2. Add a `SKILL.md` with the required frontmatter (`name`, `description`) and instructions.
3. Update the table above.
