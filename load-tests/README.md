# Camunda Load Tests

Load tests validate the reliability and performance of Camunda 8 across releases and development branches. They can be created via automated GitHub Actions workflows or manually (via Makefiles) on a GKE cluster (`camunda-benchmark-prod`), deploying the [Camunda Platform Helm Chart](https://github.com/camunda/camunda-platform-helm) and a custom [load test Helm chart](https://github.com/camunda/camunda-load-tests-helm).

For background on goals and test variants, see the [reliability testing documentation](../docs/testing/reliability-testing.md). For the Reliability Testing team's mission, scope, and responsibilities, see the [team handbook page](https://github.com/camunda/company-handbook/blob/main/departments/products/engineering/organization-teams-in-r-d/qa-engineering/reliability-testing/index.md).

## Directory Layout

|   Directory    |                                                                                         Description                                                                                         |
|----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `setup/`       | Makefiles, shell scripts, and Helm values for deploying load tests ([README](setup/README.md))                                                                                              |
| `load-tester/` | Java load test applications (starters and workers) ([README](load-tester/README.md))                                                                                                        |
| `loadtestctl/` | CLI to verify tests, access deployments, and generate reports ([README](loadtestctl/README.md))                                                                                             |
| `docs/`        | Additional documentation: [metrics](docs/metrics.md), [scripts](docs/scripts/README.md), [past failures](docs/failures/README.md), [new stable branch checklist](docs/new-stable-branch.md) |

## Quick Start

### Via GitHub Actions (recommended)

Trigger the [Camunda load test workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml) via the UI. Select a branch, name your test, and choose a scenario.

### Via Makefile (manual)

Prerequisites: access to the GKE benchmark cluster via [Teleport](https://camunda.teleport.sh).

```bash
cd load-tests/setup
./newLoadTest.sh <name> <storage-type> <ttl-days> <enable-optimize>
cd <name>
make install
```

See the [setup README](setup/README.md) for full details.

## Workflow Overview

All automated load tests flow through `camunda-load-test.yml`, which:

1. Builds the images with the reusable [`camunda-load-test-build.yml`](../.github/workflows/camunda-load-test-build.yml) ;
2. Then deploys with the reusable [`camunda-load-test-deploy.yml`](../.github/workflows/camunda-load-test-deploy.yml).

It uses the same Makefiles and scripts as manual deployments.

```mermaid
graph TD
    subgraph "Scheduled Triggers"
        SCHEDULED["camunda-scheduled-release-<br/>load-tests.yml<br/><i>Weekdays 00:00 UTC</i>"]
        DAILY["camunda-daily-load-tests.yml<br/><i>Weekdays 02:00 UTC</i>"]
        WEEKLY["camunda-weekly-load-tests.yml<br/><i>Monday 01:00 UTC</i>"]
        STABLE_STRESS["camunda-stable-stress-tests.yml<br/><i>Monday 07:00 UTC</i>"]
        ROLLING["zeebe-update-long-running-<br/>migrating-benchmark.yaml<br/><i>Monday 00:00 UTC</i>"]
        CLEANUP["camunda-load-test-ttl-cleanup.yml<br/><i>Daily 04:00 UTC</i>"]
    end

    subgraph "Event Triggers"
        PR["camunda-pr-load-test.yaml<br/><i>PR label: benchmark-&lt;storage&gt;-&lt;protocol&gt;</i>"]
        ADHOC["Manual workflow_dispatch"]
    end

    subgraph "Reusable Workflows"
        RELEASE["camunda-release-load-test.yaml<br/><i>workflow_call</i>"]
        CORE["camunda-load-test.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        BUILD["camunda-load-test-build.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        DEPLOY["camunda-load-test-deploy.yml<br/><i>workflow_call</i>"]
        ECS["camunda-ecs-weekly-load-test.yaml<br/><i>workflow_call + workflow_dispatch</i>"]
        VERIFY["camunda-verify-and-cleanup-<br/>load-test.yml<br/><i>workflow_call</i>"]
        VARIANT["stress-load-test.yml<br/><i>workflow_call + workflow_dispatch</i>"]
        PUBLISH["load-test-publish-results.yml<br/><i>workflow_call</i>"]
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
    DAILY -- "one call per variant<br/>(matrix)" --> VARIANT
    DAILY -- "aggregate metrics, GCS,<br/>Slack summary" --> PUBLISH
    STABLE_STRESS -- "one call per stable<br/>branch and storage" --> VARIANT
    STABLE_STRESS -- "aggregate metrics, GCS,<br/>Slack summary" --> PUBLISH
    VARIANT -- "scenario: stress" --> CORE
    VARIANT -- "profiles each variant<br/>after the soak" --> PROFILE
    VARIANT -- "45 min soak, then<br/>snapshot metrics" --> METRICS
    VARIANT -- "delete namespace<br/>after metrics and profiling" --> DELETE
    WEEKLY -- "main: 3 parallel calls,<br/>realistic, opensearch-realistic,<br/>rdbms-realistic" --> CORE
    WEEKLY -- "main: ECS" --> ECS
    WEEKLY -- "stable: 1 job per branch<br/>(cross-branch ref)" --> CORE
    ROLLING -- "latest release tag<br/>custom helm values" --> CORE
    RELEASE -- "scenario: realistic<br/>orchestration-tag" --> CORE
    PR -- "scenario: stress" --> CORE
    PR -- "profile path:<br/>after 45min wait" --> PROFILE
    PR -- "metrics path:<br/>15min warmup + 30min window,<br/>compare vs daily-on-main" --> METRICS
    ADHOC --> CORE
    ADHOC --> RELEASE

    CORE -- "build images<br/>(skipped with reuse-tag)" --> BUILD
    CORE -- "deploy the cluster under test<br/>(stable branches: @main with<br/>their own target-version)" --> DEPLOY
    DEPLOY -- "newLoadTest.sh + make install" --> MAKEFILE
    MAKEFILE -- "Helm install" --> GKE
    PROFILE -- "async-profiler" --> GKE
    VERIFY -- "kubectl wait" --> GKE
    VERIFY -- "delegate cleanup" --> DELETE
    PR -- "auto cleanup after<br/>metrics comment posts" --> DELETE
    PR -- "cleanup on label removal / PR close" --> DELETE
    DELETE -- "kubectl delete ns" --> GKE
    CLEANUP -- "kubectl delete expired ns" --> GKE
```

### Stable branches

The workflows on `main` call the load test workflows of each stable branch (`@stable/8.x`).
From `stable/8.8`, the branch builds its images itself and calls the deployment workflow of `main`,
with the setup folder of its own version.

```mermaid
graph
    subgraph "Callers on main"
        SCHEDULED["camunda-scheduled-release-load-tests.yml"]
        WEEKLY["camunda-weekly-load-tests.yml"]
        STABLE_STRESS["camunda-stable-stress-tests.yml"]
        STRESS["stress-load-test.yml"]
    end

    subgraph "stable/8.x"
        RELEASE["camunda-release-load-test.yaml"]
        CORE["camunda-load-test.yml"]
        BUILD["camunda-load-test-build.yml"]
    end

    subgraph "main"
        DEPLOY["camunda-load-test-deploy.yml"]
        SETUP["load-tests/setup/stable-8x/"]
        NOTE_SETUP["setup folder of each supported version"]:::note
    end


    SCHEDULED -- "Weekdays 00:00 UTC" --> RELEASE
    WEEKLY -- "Monday 01:00 UTC" --> CORE
    STABLE_STRESS -- "Monday 07:00 UTC" --> STRESS
    STRESS -- "scenario: stress" --> CORE

    RELEASE -- "scenario: realistic" --> CORE
    CORE -- "build images" --> BUILD
    BUILD -- "version-specific<br/>images" --> CORE
    CORE -- "@main<br/>target-version: stable-8x + version-specific images" --> DEPLOY
    DEPLOY -- "newLoadTest.sh --target-version" --> SETUP

    NOTE_SETUP -.- SETUP

    classDef note fill:#fff8c5,stroke:#d4a72c,color:#333,font-style:italic
```

### Schedule

|       Time        |                  Workflow                  | Frequency |
|-------------------|--------------------------------------------|-----------|
| 01:00 UTC Monday  | `camunda-weekly-load-tests.yml`            | Weekly    |
| 00:00 UTC Mon-Fri | `camunda-scheduled-release-load-tests.yml` | Weekdays  |
| 02:00 UTC Mon-Fri | `camunda-daily-load-tests.yml`             | Weekdays  |
| 04:00 UTC         | `camunda-load-test-ttl-cleanup.yml`        | Daily     |
| 07:00 UTC Monday  | `camunda-stable-stress-tests.yml`          | Weekly    |

For detailed inputs, triggers, and job definitions, see each workflow's header comments in [`.github/workflows/`](../.github/workflows/).

## Setup

![setup-load-test](docs/assets/setup-load-test.jpg)

The setup for all of our load tests is equal for better comparability, and consists of three main ingredients.

1. The official [Camunda Platform Helm Chart](https://github.com/camunda/camunda-platform-helm), taking care of the general set up of our Camunda 8 Platform.
2. A custom Helm chart ([camunda-load-tests](https://github.com/camunda/camunda-load-tests-helm)) to set up our load test applications.
3. A local Helm chart ([`load-test-setup`](setup/charts/load-test-setup)) that provisions everything around the namespace: the namespace itself, credentials, secondary storage, Keycloak, and supporting infra. See [Configuring the `load-test-setup` chart](#configuring-the-load-test-setup-chart) below.

By default, the full Camunda Platform is deployed, including Orchestration Cluster (OC), Optimize (with history cleanup), Connectors (with OIDC authentication), and Identity with Keycloak as identity provider. This ensures load tests validate the system in a production-like configuration. Optimize can be disabled via the `enable-optimize` workflow input or the `newLoadTest.sh` script parameter. We always run load tests with a three-node OC cluster, configured with three partitions and a replication factor of three. Depending on the version of Camunda/Zeebe, we might only deploy Zeebe Brokers and the Zeebe (standalone) gateway (with two replicas) only (pre 8.8).

An Elasticsearch cluster with three nodes is deployed as well, which is used to validate the performance of the exporters. Exporting and archiving throughput must be able to sustain the load of the cluster. The Elasticsearch cluster is managed by the [Elastic Cloud on Kubernetes (ECK) operator](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s) via an `Elasticsearch` custom resource — see the [setup README](setup/README.md#eck-elasticsearch) for configuration details.

Keycloak is deployed via the [Keycloak Operator](https://www.keycloak.org/guides#operator) into the load test's own namespace, backed by its own dedicated PostgreSQL cluster — see the [load test setup chart README](setup/charts/load-test-setup/README.md#keycloak) for details.

Our [load test Helm Chart](https://github.com/camunda/camunda-load-tests-helm) deploys different load test applications. They can be distinguished into workers and starters. The related code can be found in the [Camunda mono repository](https://github.com/camunda/camunda/tree/main/load-tests/load-tester).

Depending on the test variant, different process models are created and executed by the Starter and Worker applications. They only differ in configurations, which can be done by the respective [camunda-load-test](https://github.com/camunda/camunda-load-tests-helm) Helm chart, and their [values files](https://github.com/camunda/camunda-load-tests-helm/blob/main/charts/camunda-load-tests/values.yaml).

All of this is deployed in an Infra-team-maintained Google Kubernetes Engine (GKE) cluster (`camunda-benchmark-prod`). Access is managed via [Teleport](https://camunda.teleport.sh). Container images are stored in `registry.camunda.cloud/team-zeebe`. Details about the benchmark cluster infrastructure can be found in the [infra-core repository](https://github.com/camunda/infra-core/), and specifically in the [benchmark cluster access guide](https://github.com/camunda/infra-core/blob/stage/docs/kubernetes-cluster/benchmark-cluster-access.md).

For posterity, the deployment between 8.8 and pre-8.8 differs slightly. The Platform Helm Chart will now deploy a single Camunda application (replicated), whereas previously, the Zeebe Brokers and Zeebe Gateways were deployed standalone.

![setup](docs/assets/setup.png)

### Configuring the `load-test-setup` chart

The [`load-test-setup`](setup/charts/load-test-setup) chart exposes its own [values](setup/charts/load-test-setup/values.yaml) (e.g. Elasticsearch/OpenSearch/PostgreSQL sizing, etc.). There are three ways to override them, depending on how the load test was created:

1. **Editing the generated files:** `./newLoadTest.sh` creates a `load-test-setup-values.yaml` file at the root of the namespace folder. Edit it, then reapply with `make install-load-test-setup`. This is the preferred place for local changes and those you want to keep across reinstalls (e.g. after a TTL cleanup).
   See [setup README](setup/README.md#local-modifications).

2. **Running an ad-hoc load test manually:** pass overrides at install time via
   `additional_load_test_setup_configuration`, without editing any file:

   ```sh
   make install additional_load_test_setup_configuration="--set elasticsearch.storage.requests=64Gi"
   ```
3. **Via the GitHub Actions workflow:** set the `load-test-setup-helm-values` input on the [Camunda load test GitHub workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml), e.g. `--set elasticsearch.storage.requests=64Gi`. See [Workflow inputs, Helm values, and common pitfalls](#workflow-inputs-helm-values-and-common-pitfalls) below.

### Secondary Storage Options

Load tests can be configured with different secondary storage backends to validate Camunda's performance and reliability across various deployment scenarios:

* **Elasticsearch** (default): Deploys a three-node Elasticsearch cluster managed by the [ECK operator](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s). This is the standard configuration used to validate exporter performance and archiving throughput.
* **OpenSearch**: Deploys an OpenSearch cluster as an alternative to Elasticsearch.
* **PostgreSQL**: Deploys a PostgreSQL database for RDBMS-based secondary storage testing.
* **MySQL**: Deploys a MySQL database for RDBMS-based secondary storage testing.
* **MariaDB**: Deploys a MariaDB database for RDBMS-based secondary storage testing.
* **MSSQL**: Deploys an MSSQL database for RDBMS-based secondary storage testing.
* **Oracle**: Deploys an Oracle database for RDBMS-based secondary storage testing.
* **None**: Runs load tests without any secondary storage. This is useful for testing the core orchestration engine performance in isolation, without the overhead of exporting data to a secondary database. In this mode, Camunda exporters are disabled.

The secondary storage type can be specified when creating a load test via the `newLoadTest.sh` script or the GitHub workflow inputs.

## Observability

Observability plays a vital role in running load tests. Since the beginning of our load testing practices, the Zeebe team has spent significant efforts adding metrics into the system and building Grafana dashboards to support them.

The metrics exported by our applications are stored in a [Prometheus instance](https://monitor.benchmark.camunda.cloud/) and can be observed with the [Grafana instance](https://dashboard.benchmark.camunda.cloud/?orgId=1). These applications sit behind a vouch-enabled proxy, so only Okta login is required to access them.

A general Grafana dashboard covering all sorts of metrics is the [Zeebe Dashboard](https://github.com/camunda/camunda/blob/main/monitor/grafana/zeebe.json). There are more tailored dashboards in the corresponding monitoring folder.

More details about observability can be read [here](../docs/observability.md).

For a full list of Prometheus metrics, SLO targets, and PromQL queries used to evaluate load tests, see [docs/metrics.md](docs/metrics.md).

### Historical results archive (GCS)

The daily stress-test workflow (`camunda-daily-load-tests.yml`, through the shared
`load-test-publish-results.yml`) persists each run's aggregated metrics, variant manifest, full
`loadtestctl report` per variant, and flamegraphs to
`gs://camunda-benchmark-load-test-results-prod/automated/daily/stress/<benchmark>/`, outliving both
the 90-day GH Actions artifact retention and the Prometheus retention window. The workflow uploads
them with [`loadtestctl archive`](loadtestctl/README.md#archive), which defines the layout.

To list available runs and then download one for local analysis:

```bash
gcloud storage ls gs://camunda-benchmark-load-test-results-prod/automated/daily/stress/
gcloud storage cp -r gs://camunda-benchmark-load-test-results-prod/automated/daily/stress/<benchmark>/ ./<local-dir>/
```

To backfill a run whose upload failed, download its artifacts (within their 90-day retention) and
run the same command locally. It needs `gcloud` authenticated with write access to the bucket.
Check the plan with `--dry-run` first:

```bash
run_id=<id of the camunda-daily-load-tests.yml run>
benchmark=<benchmark>
gh run download "$run_id" --repo camunda/camunda --name "daily-load-test-metrics-$benchmark" --dir data
gh run download "$run_id" --repo camunda/camunda --pattern 'load-test-report-*' --dir reports
gh run download "$run_id" --repo camunda/camunda --pattern 'flamegraph-*' --dir flamegraphs
load-tests/loadtestctl/loadtestctl archive "$benchmark" --prefix automated/daily/stress \
  --metrics-dir data --reports-dir reports --flamegraphs-dir flamegraphs --dry-run
```

For the stable stress tests, use the id of the `camunda-stable-stress-tests.yml` run, the
`stable-stress-metrics-$benchmark` artifact and `--prefix automated/weekly/stress-stable`.

See `camunda/infra-core`'s
[`docs/benchmark/load-test-results-storage.md`](https://github.com/camunda/infra-core/blob/stage/docs/benchmark/load-test-results-storage.md)
for the bucket setup.

### Accessing metrics via Claude Code (Grafana MCP)

If you are using Claude Code and have kubectl access to the benchmark cluster, you can query
Prometheus directly inside a Claude session using the `mcp__grafana__*` tools — no browser or
manual port-forward required.

**Prerequisites:**

1. Active Teleport session with kubectl access to the benchmark cluster.

2. A Grafana service account token. Generate one in the Grafana UI under
   *Administration → Service Accounts*, with the `Viewer` role. Store it locally:

   ```bash
   echo "<YOUR_TOKEN>" > ~/.grafana-sa-token
   ```
3. Install the `mcp-grafana` binary:

   ```bash
   pip install mcp-grafana
   ```
4. Create a wrapper script at `~/.local/bin/grafana-mcp-wrapper.sh`:

   ```bash
   #!/bin/bash
   set -e
   export GRAFANA_SERVICE_ACCOUNT_TOKEN=$(cat "$HOME/.grafana-sa-token")
   export GRAFANA_URL="http://localhost:3000"

   # Port-forward bypasses the Vouch SSO proxy in front of dashboard.benchmark.camunda.cloud
   kubectl port-forward -n monitoring svc/kube-prometheus-stack-grafana 3000:80 \
     >>/tmp/grafana-pf.log 2>&1 &
   PF_PID=$!
   trap "kill $PF_PID 2>/dev/null" EXIT TERM INT

   sleep 2
   mcp-grafana "$@"
   ```

   ```bash
   chmod +x ~/.local/bin/grafana-mcp-wrapper.sh
   ```
5. Register it as an MCP server in Claude Code:

   ```bash
   claude mcp add -s user grafana -- ~/.local/bin/grafana-mcp-wrapper.sh
   ```

   Restart Claude Code for the change to take effect.

**Usage in Claude Code sessions:**

Always call `mcp__grafana__check_datasources_health()` first to confirm the `prometheus`
datasource is reachable. Then discover metric names before writing any PromQL query — guessed
names return empty results silently:

```bash
mcp__grafana__list_prometheus_metric_names(datasourceUid="prometheus", regex="zeebe.*", limit=50)
```

For the full list of metric names and PromQL queries, see [docs/metrics.md](docs/metrics.md).
The `load-test-ops` skill ([skills/load-test-ops/SKILL.md](skills/load-test-ops/SKILL.md))
documents known dashboard UIDs for the benchmark cluster.

## When Load Tests Run

Load tests are triggered on different occasions (per release, weekly, daily, or ad-hoc), each targeting different use cases and versions. They build on a common [setup](#setup), but differ in details (for example, stress tests use smaller secondary storage disks) and in the [test variants](../docs/testing/reliability-testing.md#endurance-test-variants) defined in the reliability testing documentation.

### Release load tests (endurance test)

For every [supported/maintained](https://github.com/camunda/company-handbook/blob/main/departments/products/engineering/processes-technical-processes-and-standards/standard-and-extended-support-periods/index.md) version, we run a continuous endurance test with a realistic workload. They are created or updated [as part of the release process](https://github.com/camunda/zeebe-engineering-processes/blob/main/src/main/resources/release/setup_benchmark.bpmn), which triggers the [Camunda release load test workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-release-load-test.yaml).

**Goal:** Validating the long-term reliability of our releases and detecting earlier issues, especially with alpha versions and updates.

**Validation:** The tailored [Camunda Performance Dashboard](https://dashboard.benchmark.camunda.cloud/d/camunda-performance-dashboard/camunda-performance) can be used to observe and validate the performance of the different load tests. In addition alerts have been configured to notify the team of any performance regressions or anomalies.

#### Release load test and process integration

The [release load test GitHub workflow](https://github.com/camunda/camunda/blob/a78705f4b709733a7c05d400932bad2cee3cdc35/.github/workflows/camunda-release-load-test.yaml) acts as an abstraction layer between the [monorepo BPMN release process](https://github.com/camunda/zeebe-engineering-processes/blob/main/src/main/resources/release/setup_benchmark.bpmn) and the underlying load test infrastructure, with a simple public API accepting `name` and `tag` as required inputs, plus optional per-component image tag overrides (`optimize-tag`, `identity-tag`, `connectors-tag`).

```mermaid
%%{init: {'flowchart': {'nodeSpacing': 150, 'rankSpacing': 90}}}%%
graph TD
    subgraph "Callers"
        BPMN["Release Process<br/>(BPMN)"]
        SCHEDULE["Daily Smoke Tests<br/>(weekdays 00:00 UTC)"]
    end

    subgraph "Abstraction Layer — camunda-release-load-test.yaml"
        direction TB
        API["Public API<br/>inputs: name, tag<br/>optional: optimize-tag, identity-tag, connectors-tag"]
        SANITIZE["Sanitize inputs"]
        API --> SANITIZE
    end

    subgraph "Implementation — camunda-load-test.yml"
        LOAD["Create load test cluster<br/>• orchestration-tag: &lt;tag&gt;<br/>• scenario: realistic<br/>• ttl: 60 days"]
    end

    BPMN -->|"workflow_dispatch<br/>name + tag"| API
    SCHEDULE -->|"workflow_call @stable/8.x<br/>name + tag"| API
    SANITIZE --> LOAD

    subgraph "Verification — camunda-verify-and-cleanup-load-test.yml"
        VERIFY["await-load-test action<br/>• pod readiness<br/>• gateway connectivity"]
        CLEANUP["Delete namespace"]
        VERIFY --> CLEANUP
    end

    SCHEDULE -->|"after load test"| VERIFY
```

This decoupling provides several benefits:

- **Clear API**: The release process only needs to provide a test name and tag — implementation details (official images, realistic scenario, TTL) are encapsulated in the release load test workflow.
- **Independent evolution**: Changes to load test infrastructure (helm values, Makefiles, scripts) don't require changes to the release process BPMN.
- **Per-branch workflows**: Each stable branch has its own copy of the release load test workflow (via backports), ensuring the correct infrastructure files are used for each version.
- **Daily smoke tests**: The [scheduled release load test workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-scheduled-release-load-tests.yml) validates daily that release load tests can be created for all active stable branches.

#### Setup and integration

The release load tests are created as part of the [release process](https://github.com/camunda/zeebe-engineering-processes/blob/main/src/main/resources/release/setup_benchmark.bpmn#L7-L18) via a "Setup benchmark" sub-process.

![setup-benchmark](docs/assets/setup_benchmark.png)

The REST-Connector calls the GitHub API (`https://api.github.com/repos/camunda/camunda/actions/workflows/camunda-release-load-test.yaml/dispatches`) to trigger the [Camunda release load test workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-release-load-test.yaml) on a specific git reference.

> [!Important]
> This event will only trigger a workflow run if the workflow file exists on the default branch.
> https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#workflow_dispatch

An example payload:

```json
{
    "ref": workflow_ref_name,
    "inputs": {
      "name": benchmark_name,
      "tag": release_tag,
      "optimize-tag": "optional, Docker Hub tag for Optimize",
      "identity-tag": "optional, Docker Hub tag for Identity",
      "connectors-tag": "optional, Docker Hub tag for Connectors"
    }
}
```

Example values from a past release:

|      Variable       |  Example Value  |             Description             |
|---------------------|-----------------|-------------------------------------|
| `workflow_ref_name` | `stable/8.7`    | The stable branch to trigger on     |
| `release_tag`       | `8.7.17`        | The release tag to use for the test |
| `benchmark_name`    | `release-8-7-x` | The name of the load test           |

> [!NOTE]
> The scheduled release load test workflow pins a release tag per branch in its `versions` job. Renovate bumps the patch version. Update `.github/workflows/camunda-scheduled-release-load-tests.yml` manually for a new minor version.

#### Daily smoke tests

The [scheduled release load test workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-scheduled-release-load-tests.yml) runs on weekdays to validate that release load tests can be created for the currently active stable branches and `main`. Each branch's load test is created by calling the release load test workflow on that branch (`@stable/8.x`), ensuring the correct infrastructure files are used.

After deployment, each load test is verified by the [verify-and-cleanup workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-verify-and-cleanup-load-test.yml), which:

1. Waits for all pods to be ready
2. Checks gateway connectivity via the `app.connected` gauge metric
3. Deletes the namespace (regardless of verification outcome)

Results are posted to the `#reliability-testing-alerts` Slack channel.

> [!Note]
> The scheduled workflow uses hardcoded release tags per stable branch, and are updated by renovate.

### Weekly load tests (endurance test)

Weekly load tests run against the state of the **main** branch via the [Camunda load test GitHub workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml). They are automatically created every Monday and run for four weeks, then cleaned up by the [TTL checker](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-load-test-ttl-cleanup.yml). This results in several concurrent weekly tests (multiple variants × four weeks).

The weekly tests cover endurance testing with the [realistic workload](../docs/testing/reliability-testing.md#realistic-load). There are different variants covering different storage backends, such as Elasticsearch, OpenSearch, and PostgreSQL.

**Goal:** Validating the long-term reliability of the current main, detecting newly introduced instabilities, memory leaks, and performance degradation.

**Validation:** The tailored [Camunda Performance Dashboard](https://dashboard.benchmark.camunda.cloud/d/camunda-performance-dashboard/camunda-performance) can be used to observe and validate the performance of the different load tests. In addition alerts have been configured to notify the team of any performance regressions or anomalies.

Example running tests (naming pattern: `medic-y-<year>-<week>-<sha>-<variant>-realistic`):

- `medic-y-2025-22-a60d64da-realistic`
- `medic-y-2025-22-a60d64da-rdbms-realistic`

> [!IMPORTANT]
> **Expectations:** If an issue prevents a test from working properly and no workaround is available, the test can be deleted to save resources.

### Daily load tests (stress test)

Daily stress tests run against the state of the **main** branch via the [Daily load tests GitHub workflow](../.github/workflows/camunda-daily-load-tests.yml), in four variants: gRPC and REST (both against Elasticsearch), and no-secondary-storage in both gRPC and REST flavors (exporters disabled). All use the same [stress-load-test.yml](../.github/workflows/stress-load-test.yml) workflow and measure for 45 minutes (15 min warmup, then a 30 min measured window, the same as the PR load test). Profiling follows the soak, and the namespace is deleted after metrics and profiling are done.

The supported stable branches get the same stress test weekly, on Mondays, via the [Stable branches stress tests GitHub workflow](../.github/workflows/camunda-stable-stress-tests.yml): gRPC with Elasticsearch and gRPC without secondary storage per branch, with a separate Slack summary and GCS archive (`gs://camunda-benchmark-load-test-results-prod/automated/weekly/stress-stable/<benchmark>/`). Each branch is built and deployed by its own `camunda-load-test.yml`, profiling, metrics and cleanup run from main.

**Goal:** Validating the reliability and performance of the current main under stress, and detecting newly introduced instabilities with a short feedback loop.

**Benefits:**

- Better overview of system performance trends over time
- Earlier regression detection — shorter feedback loop when something breaks
- Daily sanity check that load tests work with current Helm charts and application

**Validation:** Every day stress test results are posted to slack - in #reliability-testing-alerts channel. Based on the results a seven day trend is calculated. The results are extracted based on prometheus metrics which are collected via the [camunda-load-test-metrics.yaml](../.github/workflows/camunda-load-test-metrics.yaml).

**Profiling:** Every stress test variant is profiled by [`profile-load-test.yml`](../.github/workflows/profile-load-test.yml).

Before the metrics window starts the stress tests get a 15 minute warmup period. Profiling starts after the soak, so the profiler does not run during the measured window.

### Ad-hoc load tests

On top of the previous automated occasions, when load tests run, we support running ad-hoc load tests. They can be either set up by labeling an existing pull-request (PR) at the mono repository with a **benchmark** label, using the [Camunda load test GitHub workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml), or deploying the [Camunda Platform](https://github.com/camunda/camunda-platform-helm) and [load test](https://github.com/camunda/camunda-load-tests-helm) Helm Charts [manually](setup/README.md).

**Goal:** The goal of these ad-hoc load tests is to have a quick way to validate certain changes (reducing the feedback loop). The intentions can be manifold, may it be stability/reliability, performance, or something else.

**Validation:** The tailored [Camunda Performance Dashboard](https://dashboard.benchmark.camunda.cloud/d/camunda-performance-dashboard/camunda-performance) can be used to observe and validate the performance of the different load tests. For more in-depth analysis, the more general [Zeebe Dashboard](https://dashboard.benchmark.camunda.cloud/d/zeebe-dashboard/zeebe?orgId=1) can be used as well.

**Requirement:** Please make sure that load test namespaces are always prefixed with your initials, to allow us to identify who created the tests and reach out if necessary. Note that the `c8-` namespace prefix is added implicitly by the tooling (due to cluster access policies). For example, a name like `pp-stable-vms-october` will result in the Kubernetes namespace `c8-pp-stable-vms-october`.

> [!NOTE]
> Ad-hoc load tests get by default a TTL of one day - if you need to run load tests for a longer time, you will need to adjust the TTL accordingly.

#### Labeling a PR

It is as easy as it sounds; we can label an existing PR with a benchmark label, which triggers a [GitHub Workflow](https://github.com/camunda/camunda/blob/main/.github/workflows/camunda-pr-load-test.yaml). The workflow will build a new Docker image, based on the PR branch, and deploy a new load test against this version.

The label selects the secondary storage and the client protocol: `benchmark-<storage>-<protocol>`, for example `benchmark-elasticsearch-rest` or `benchmark-none-grpc`. All storages have a REST label. Only Elasticsearch and `none` have a gRPC label, because only these setups have a daily gRPC run to compare with. See the [benchmark labels](https://github.com/camunda/camunda/labels?q=benchmark-).

> [!NOTE]
> This method allows no specific configuration or adjustment. If this is needed, triggering the [Camunda load test GitHub workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml) is recommended.

Load tests started by labeling a PR will always run a stress test (no endurance test). Running Camunda applications will be profiled after a warm up period, and metrics will be collected during the subsequent steady-state period. Afterwards the results will be shared via a comment on the PR.

- **Profile path:** after the 15-minute warmup and the 30-minute metrics window, async-profiler samples each pod and the flamegraph comment is posted as soon as artifacts upload. No dependency on the metrics path.
- **Metrics path:**
  1. Waits 15 minutes (warmup), then 30 minutes (metrics accumulation), so PromQL `rate`/`increase` numbers cover steady-state traffic with no ramp-up bias.
  2. Resolves the last completed daily-on-main run via the GitHub Actions API ([`.github/scripts/resolve-daily.py`](../.github/scripts/resolve-daily.py)), walking back up to 7 business days. Derives the daily comparison anchor from `soak.started_at + 45 min` to match the same post-warmup slice as the PR side.
  3. Calls the reusable [`camunda-load-test-metrics.yaml`](../.github/workflows/camunda-load-test-metrics.yaml) workflow against the PR's namespace and the resolved daily namespace, both over an 1800s window.
  4. Renders a Current / Daily / Optimal / Δ table from [`docs/scripts/queries.yaml`](docs/scripts/queries.yaml) and [`docs/scripts/optimal.json`](docs/scripts/optimal.json), with per-metric tolerances driving the verdict (✅/⚠️/❔). The optimal values depend on the start rate, so `optimal.json` overrides them for each storage type that runs at a different rate (`none`). Missing daily values render as `-` so the comment still posts when no completed daily run is found.
  5. Tears the PR namespace down once the comparison comment is posted, so namespaces no longer linger after the metrics window closes. Event-driven cleanup on label removal / PR close is unchanged.

A new commit on the PR cancels the in-flight run — including mid-sleep waits — and redeploys fresh. This is handled by job-level concurrency in [`pr-load-test-dispatch.yml`](../.github/workflows/pr-load-test-dispatch.yml), keyed per-DB and per-PR.

#### Trigger Camunda load test GitHub workflow (recommended)

The [Camunda load test GitHub workflow](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml) is the **easiest** way to run a load test for a specific branch or main (default) with more customization. We support setting up load tests for different Camunda/Zeebe versions by selecting the specific workflow revision as part of the workflow dispatch form (UI).

In practice, most ad-hoc runs only need a test `name`, a Git `ref`, a built-in `scenario`, and optional Helm overrides. The workflow supports:

* Specification of the Camunda/Zeebe version to test against (by selecting the workflow revision) — will make sure to use the right Camunda Platform Helm Chart version and values file.
* Specification of the branch to test against (default: main) — will build a Docker image based on the specified branch and be used for the cluster under test and load test applications.
* Specification of a workload scenario (`stress`, `realistic`, `typical`, `latency`, or `archiver`) — making it easy to start from a known workload profile before applying targeted overrides.
* Specification of the time to live (TTL) for the load test — making sure that the load test is automatically cleaned up after the specified time.
* Specification of an existing Docker image to use — making it possible to reuse existing images.
* Specification of platform chart overrides via `platform-helm-values` — for example orchestration sizing, env vars, and image-related settings.
* Specification of load test chart overrides via `load-test-load` — for example starter rate, worker replicas, and BPMN/payload paths.
* Specification of load-test-setup chart overrides via `load-test-setup-helm-values` — for example secondary storage disk size.

![load-test-gha](docs/assets/load-test-gha.png)

To run several tests from one build, trigger [`camunda-load-test-build.yml`](https://github.com/camunda/camunda/actions/workflows/camunda-load-test-build.yml) once with an `image-tag` of your choice and pass that tag as `reuse-tag` to each load test.

##### Workflow inputs, Helm values, and common pitfalls

Use the workflow inputs as follows:

- `scenario`: picks the base workload profile to run.
- `platform-helm-values`: passes extra flags to the [Camunda Platform Helm Chart](https://github.com/camunda/camunda-platform-helm).
- `load-test-load`: passes extra flags to the [Camunda load test Helm Chart](https://github.com/camunda/camunda-load-tests-helm).
- `load-test-setup-helm-values`: passes extra flags to the local [`load-test-setup` chart](setup/charts/load-test-setup) that provisions secondary storage and supporting infra (e.g. Elasticsearch/OpenSearch/PostgreSQL, chaos-killer, metrics-exporter).

If you need custom tuning, start with the closest `scenario` and then add targeted overrides in the Helm inputs.

> [!Important]
> Follow Helm's guidance on [`--set-string`](https://helm.sh/docs/helm/helm_install/) and [values best practices](https://helm.sh/docs/chart_best_practices/values/): quote each copied `key=value` argument for shell safety, and use `--set-string` whenever the target chart value must remain a string.
>
> [!Warning]
>
> Recent team learnings showed two easy-to-miss schema validation failures:
>
> - `orchestration.env[0].value=false` can fail with `got boolean, want string` when passed as a boolean-looking value.
> - `orchestration.cpuThreadCount` is defined as a string in the Helm chart (default `"3"`), so `--set orchestration.cpuThreadCount=4` may fail while `--set-string 'orchestration.cpuThreadCount=4'` keeps the expected type.

##### Supported workload scenarios

Select the `scenario` input in the workflow dispatch form:

- `stress`: artificial stress workload (currently `300` PI/s, or `650` PI/s with secondary storage `none`; an explicit `load-test-load` such as `--set load-tester.starter.rate=...` takes precedence) for stress and quick regression validation; this is the default ad-hoc option. The rate is below the capacity on purpose, see [regression test vs maximum test](../docs/testing/reliability-testing.md#regression-test-vs-maximum-test). To find the limit, run with a higher rate (for example `--set load-tester.starter.rate=900`). Keep the rate in `setup/common.mk` and `docs/scripts/optimal.json` together.
- `realistic` — complex, customer-like workload with multi-instance activities, call activities, and DMN; use this for release-like validation and broader functional realism. See [realistic load](../docs/testing/reliability-testing.md#realistic-load).
- `typical` — straight-through baseline with a representative BPMN model and `50` PI/s target load; use it for sustained baseline comparisons. See [typical load](../docs/testing/reliability-testing.md#typical-load).
- `latency` — low-throughput artificial workload (`1` PI/s, `1` worker) to isolate latency and reduce blast radius while debugging. See [latency load test](../docs/testing/reliability-testing.md#latency-load-test).
- `archiver` — multi-instance archiver-focused scenario with no workers; use it when validating archiver or secondary-storage-related behavior. Its current wiring is defined in [`load-tests/setup/main/Makefile`](setup/main/Makefile).

For manual runs and deeper scenario details, see [`load-tests/setup/README.md`](setup/README.md#running-specific-scenarios).

##### Copy-paste-ready examples

Use the following values directly in the workflow form:

1. **Disable persistent sessions via a platform environment variable**
   - `platform-helm-values`:

     ```text
     --set 'orchestration.env[0].name=CAMUNDA_PERSISTENT_SESSIONS_ENABLED' --set-string 'orchestration.env[0].value=false'
     ```
2. **Increase broker thread counts where the chart expects strings**
   - `platform-helm-values`:

     ```text
     --set-string 'orchestration.cpuThreadCount=4' --set-string 'orchestration.ioThreadCount=4'
     ```
3. **Tune the workload chart while keeping numeric values numeric**
   - `load-test-load`:

     ```text
     --set 'starter.rate=75' --set 'workers.worker.replicas=8'
     ```
4. **Combine platform and workload overrides safely**
   - `platform-helm-values`:

     ```text
     --set-string 'orchestration.cpuThreadCount=4' --set-string 'orchestration.resources.requests.memory=4Gi' --set-string 'orchestration.resources.limits.memory=4Gi'
     ```
   - `load-test-load`:

     ```text
     --set 'starter.rate=350' --set 'workers.worker.replicas=10'
     ```
5. **Override a string path in the load test chart**
   - `load-test-load`:

     ```text
     --set-string 'starter.bpmnXmlPath=bpmn/typical_process.bpmn' --set 'starter.rate=50'
     ```
6. **Reduce the Elasticsearch disk size for a short-lived run**
   - `load-test-setup-helm-values`:

     ```text
     --set elasticsearch.storage.requests=64Gi
     ```

##### Creating load test for old versions

With the Camunda load test GitHub workflow, it is also possible to create load tests for older versions (until 8.7).

![1-main](docs/assets/1-main.png)

As part of the workflow dispatch form (UI), select the respective workflow revision for the desired version.

![2-choosing](docs/assets/2-choosing.png)

This will make sure that the right Camunda Platform Helm Chart version and values file are used for the load test set up. Respective values files can be found in the stable-8x folders in `load-tests/setup` folder. The right target version will be picked up by the GitHub Workflow on the different stable branches.

We can reference tags, branches or commit SHAs as ref. It must not necessarily correspond to the stable branch, but should be compatible with the version. This will be used to build the Docker image for the respective cluster under test and load test applications.

![3-branch](docs/assets/3-branch.png)

One not optional parameter is the name of the load test. Please make sure to use an identifiable prefix (for example your initials), to make sure we can identify who created the load test, in case we need to reach out.

![4-name](docs/assets/4-name.png)

After submitting the form you can observe the progress of the load test creation in the Actions tab of the mono repository.

![5-build](docs/assets/5-build.png)

The following image provides a summary of all the inputs that the user has provided when triggering the workflow:

![input-summary](docs/assets/input-summary.png)

#### Creating manually

As a last resort, if more customization is needed, it is also possible to manually deploy a benchmark.
For further details on this topic, follow the [README](setup/README.md) in our `load-tests/setup` directory.

#### SaaS Test

One use case for manually creating load tests is running them against a SaaS cluster.

As a precondition for such tests, you need to create a cluster in SaaS (the stage doesn't matter, may it be **DEV**, **INT,** or **PROD**). Additionally, we need client credentials deployed with the SaaS load tests, such that the starters and workers can connect to the right cluster.

For further details on this topic, follow the [README](setup/README.md#load-testing-camunda-saas) in our `load-tests/setup` directory.

## Extending Load Tests

> [!Note]
> Builds on the endurance/stress variants and release/weekly/daily schedule described in [When Load Tests Run](#when-load-tests-run) above; read that first if these terms are unfamiliar. See the [Reliability coverage Miro board](https://miro.com/app/board/uXjVJRlgaXU=/) for a visual overview of what's already covered before deciding whether something new is needed.

When a new feature lands, work through these questions:

- **What should this new test or variant achieve?** Name the goal, the specific reliability or performance property to validate, before deciding on infrastructure. This also decides which test type to run: an endurance run (release/weekly) for reliability under sustained load, or a stress run (daily) for performance under short-burst load; pick both if it's unclear which applies. See the [reliability testing documentation](../docs/testing/reliability-testing.md) for the full definitions.
- **Is the change foundational or functional?** This follows from what the change touches, not a judgment call:
  - **Foundational**: the feature changes what we need to run against, not just what we run through it. Examples: new secondary-storage support, different low-level storage mechanics. This likely means changing the [Helm setup](setup/README.md) and adding a new variant, covered by both an endurance and a stress run.
  - **Functional**: the feature is exercised through the existing engine/API surface. Check whether it's already covered by extending the load tester's process models or payloads; if not, add a new workload to the [load tester](load-tester/README.md), still using the existing variant infrastructure. Only do this when it is worth a dedicated test: a new feature not yet covered, and something customers or users commonly rely on. Reliability testing is non-functional testing, see the [reliability testing documentation](../docs/testing/reliability-testing.md), so we do not add a dedicated test for every connector or task type. For example, adding a new task type or connector to the realistic workload's process model is a functional extension, not a new variant.
- **Is it automated?** Wire the new coverage into the existing release/weekly/daily schedule rather than validating it manually once; a one-off run catches today's bug but not next release's regression.

