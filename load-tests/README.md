> [!CAUTION]
> The `setup` folder in the branch `stable/8.9` does not exist.
> To deploy a load test for the Camunda Platform 8.9, use the `stable-89` folder from the `main` branch instead.

---

# Welcome

Welcome to the Camunda Load test :wave:

## Introduction

Make sure you have access to our Google Cloud environment. Ask the team or Infra for help, if necessary.

More details can also be found in our [reliability testing documentation](../docs/testing/reliability-testing.md).

## What's next?

* [Run a load test](setup/README.md)
* [Change the Project](project/README.md)

### Via GitHub Actions (recommended)

Trigger the [Camunda load test workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml) via the UI. Select a branch, name your test, and choose a scenario.
To run several tests from one build, trigger [`camunda-load-test-build.yml`](https://github.com/camunda/camunda/actions/workflows/camunda-load-test-build.yml) once with an `image-tag` of your choice and pass that tag as `reuse-tag` to each load test.

### Via Makefile (manual)

```bash
cd load-tests/setup
./newLoadTest.sh <name> <storage-type> <ttl-days> <enable-optimize>
cd <name>
make install
```

See the [setup README](setup/README.md) for full details.

## Workflow Overview

All automated load tests flow through `camunda-load-test.yml`, which builds the images with the reusable [`camunda-load-test-build.yml`](../.github/workflows/camunda-load-test-build.yml) and deploys via the same Makefiles used for manual deployments.

```mermaid
graph TD
    subgraph "Scheduled Triggers"
        SCHEDULED["camunda-scheduled-release-<br/>load-tests.yml<br/><i>Daily 04:00 UTC</i>"]
        DAILY["camunda-daily-load-tests.yml<br/><i>Daily 04:00 UTC</i>"]
        WEEKLY["camunda-weekly-load-tests.yml<br/><i>Monday 01:00 UTC</i>"]
        ROLLING["zeebe-update-long-running-<br/>migrating-benchmark.yaml<br/><i>Monday 00:00 UTC</i>"]
        CLEANUP["camunda-load-test-ttl-cleanup.yml<br/><i>Daily 04:00 UTC</i>"]
    end

    subgraph "Event Triggers"
        PR["camunda-pr-load-test.yaml<br/><i>PR label: benchmark</i>"]
        ADHOC["Manual workflow_dispatch"]
    end

    subgraph "Reusable Workflows"
        RELEASE["camunda-release-load-test.yaml<br/><i>workflow_call</i>"]
        CORE["camunda-load-test.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        BUILD["camunda-load-test-build.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        VERIFY["camunda-verify-and-cleanup-<br/>load-test.yml<br/><i>workflow_call</i>"]
        PROFILE["profile-load-test.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        METRICS["camunda-load-test-metrics.yaml<br/><i>workflow_call + workflow_dispatch</i>"]
        DELETE["camunda-delete-load-test.yml<br/><i>workflow_call + workflow_dispatch</i>"]
    end

    subgraph "Deployment Layer"
        MAKEFILE["load-tests/setup/<br/><b>Makefile</b><br/><i>make install / make clean</i>"]
    end

    subgraph "Infrastructure"
        GKE["GKE Cluster<br/>camunda-benchmark-prod"]
    end

    SCHEDULED -- "one job per stable branch<br/>+ main, official images" --> RELEASE
    SCHEDULED -- "verify + delete namespace" --> VERIFY
    DAILY -- "scenario: stress" --> CORE
    WEEKLY -- "4 parallel calls:<br/>typical, realistic,<br/>rdbms-realistic, latency" --> CORE
    ROLLING -- "latest release tag<br/>custom helm values" --> CORE
    RELEASE -- "scenario: realistic<br/>orchestration-tag" --> CORE
    PR -- "scenario: stress" --> CORE
    PR -- "profile path:<br/>after 30min wait" --> PROFILE
    PR -- "metrics path:<br/>after 30min wait,<br/>compare vs daily-on-main" --> METRICS
    ADHOC --> CORE
    ADHOC --> RELEASE

    CORE -- "build images<br/>(skipped with reuse-tag)" --> BUILD
    CORE -- "newLoadTest.sh + make install" --> MAKEFILE
    MAKEFILE -- "Helm install" --> GKE
    PROFILE -- "async-profiler" --> GKE
    VERIFY -- "kubectl wait" --> GKE
    VERIFY -- "delegate cleanup" --> DELETE
    PR -- "auto cleanup after<br/>metrics comment posts" --> DELETE
    PR -- "cleanup on label removal / PR close" --> DELETE
    DELETE -- "kubectl delete ns" --> GKE
    CLEANUP -- "kubectl delete expired ns" --> GKE
```

### Schedule

|       Time       |                       Workflow                       | Frequency |
|------------------|------------------------------------------------------|-----------|
| 00:00 UTC Monday | `zeebe-update-long-running-migrating-benchmark.yaml` | Weekly    |
| 01:00 UTC Monday | `camunda-weekly-load-tests.yml`                      | Weekly    |
| 04:00 UTC        | `camunda-scheduled-release-load-tests.yml`           | Daily     |
| 04:00 UTC        | `camunda-daily-load-tests.yml`                       | Daily     |
| 04:00 UTC        | `camunda-load-test-clean-up.yml`                     | Daily     |

For detailed inputs, triggers, and job definitions, see each workflow's header comments in [`.github/workflows/`](../.github/workflows/). For branch-specific path differences, see [directory structure history](docs/directory-structure.md).
