# Manual set up a load test

Welcome to the manual setup of a load test. :wave:

There are two targets to run a load test against:

* [Self-Managed Zeebe Cluster](#load-testing-self-managed-zeebe-cluster)
* [Camunda SaaS Cluster](#load-testing-camunda-cloud-saas)

All guides are targeted at a Linux system.

## Requirements

To set up a load test from your local machine, you need several tools installed.

Follow these guides to install each of them:

* tsh (Teleport CLI) https://goteleport.com/docs/installation/
* Kubectl https://kubernetes.io/de/docs/tasks/tools/install-kubectl/
* Helm 3.*  https://helm.sh/docs/intro/install/
* docker https://docs.docker.com/install/
* kubens/kubectx https://github.com/ahmetb/kubectx
* yq (mikefarah, v4) https://github.com/mikefarah/yq, for the generated physical tenant and dual region values
* envsubst (GNU gettext, `gettext-base` on Debian and Ubuntu), for the dual region values
* OPTIONAL go https://golang.org/doc/install

For detailed instructions on accessing the benchmark cluster, see the [benchmark cluster access guide](https://github.com/camunda/infra-core/blob/stage/docs/kubernetes-cluster/benchmark-cluster-access.md).

Some of the necessary steps you need to take are:

```sh
## Authenticate to the benchmark cluster via Teleport
tsh login --proxy=camunda.teleport.sh:443 --auth=okta
tsh kube login camunda-benchmark-prod

## Log in to the Harbor container registry
## Zeebe team members have push access by default.
## If you don't have access, request it in the #ask-infra Slack channel.
docker login registry.camunda.cloud

## install helm
curl -fsSL -o get_helm.sh https://raw.githubusercontent.com/helm/helm/master/scripts/get-helm-3
chmod 700 get_helm.sh
./get_helm.sh

## add zeebe as helm repo
helm version
helm repo add zeebe https://helm.camunda.io
helm repo add stable https://charts.helm.sh/stable
helm repo update

## install kubens
curl -LO https://raw.githubusercontent.com/ahmetb/kubectx/master/kubens
install kubens /usr/local/bin/
```

### Best Practices Windows

Running the load tests with Windows is possible, with the help of the [Windows Subsystem for Linux](https://docs.microsoft.com/en-us/windows/wsl/install-win10).
The setup changes slightly compared to the Linux setup.

These are the components to install on Windows:
* Docker

These are the components to install within the WSL:
* tsh (Teleport CLI) https://goteleport.com/docs/installation/
* Kubectl https://kubernetes.io/de/docs/tasks/tools/install-kubectl/
* Helm 3.*  https://helm.sh/docs/intro/install/
* kubens/kubectx https://github.com/ahmetb/kubectx

When following the instructions above, execute all commands that deal with Docker in a Windows shell, and execute all other commands in the WSL shell.

## Load testing Self-Managed Zeebe Cluster

### Default deployment

By default, a load test deploys the full Camunda Platform, including:

* **Orchestration cluster** (Gateway, Webapps incl. Identity, Operate, Tasklist and Zeebe brokers as Camunda application)
* **Elasticsearch** as secondary storage, deployed as an [ECK](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s)-managed cluster via the `load-test-setup` chart
* **Optimize** with history cleanup (1-day TTL)
* **Connectors** with OIDC authentication
* **Identity + Keycloak** for OIDC-based authentication

Shared baseline platform config lives in `camunda-platform-values-defaults.yaml`; storage-specific overrides live in `camunda-platform-values-${secondaryStorage}.yaml`.

### How to set up a load test namespace

`loadtestctl scaffold` (see [`load-tests/loadtestctl`](../loadtestctl/README.md)) creates the folder of
a load test namespace. It needs [uv](https://docs.astral.sh/uv/); the examples run the wrapper
`../loadtestctl/loadtestctl` from this folder.
Each stable version has its own subfolder (`stable-87`, `stable-88`, …) so all version setups live
on `main` without backports. `--target-version` picks one, defaulting to `main`:

```sh
../loadtestctl/loadtestctl scaffold --target-version stable-89 my-test   # stable/8.9 setup
../loadtestctl/loadtestctl scaffold --help                               # arguments, options, storage per version
```

The usage, from `loadtestctl scaffold --help`:

```sh
Usage: loadtestctl scaffold [OPTIONS] [NAMESPACE] [SECONDARY_STORAGE] [TTL_DAYS] [ENABLE_OPTIMIZE]

Arguments:
  NAMESPACE          Base namespace name. Prefixed with "c8-" if missing.
  SECONDARY_STORAGE  Secondary storage, allowed values depend on --target-version (see below).
                     Default: elasticsearch.
  TTL_DAYS           Namespace TTL in days. Default: 1.
  ENABLE_OPTIMIZE    true or false. Default: true. Ignored without secondary storage.

Examples:
  loadtestctl scaffold demo
  loadtestctl scaffold perf elasticsearch 3 true
  loadtestctl scaffold perf postgresql 3 true --use-pgbouncer
```

As you can see, you can create a test (namespace) by passing a name; other parameters are optional. Like, secondary storage, TTL, and whether Optimize should be enabled.

Example:

```sh
../loadtestctl/loadtestctl scaffold my-load-test-name
```

A new folder is created with the given name, containing a rendered Makefile, Helm values, and a local "load-test-setup" Helm chart under `charts/load-test-setup/`. The command prints `directory=<path>` for it, so `cd` into that folder to continue.

The template files live under `setup/main/`:

- `Makefile` — rendered into the namespace folder with placeholders substituted.
- `values/` — Helm values files. All installs start from
  `camunda-platform-values-defaults.yaml` (shared baseline platform config)
  and layer `camunda-platform-values-${secondaryStorage}.yaml` on top. RDBMS
  storages additionally apply `camunda-platform-values-rdbms.yaml` between
  them. For example, `elasticsearch` copies
  `camunda-platform-values-defaults.yaml`,
  `camunda-platform-values-elasticsearch.yaml`,
  `camunda-platform-override-values.yaml`, `load-test-values.yaml` and
  `values-stable.yaml`
- `databases/` — raw Kubernetes manifests for MSSQL and Oracle (no public
  Helm chart). Copied into the namespace folder only when the matching
  storage is chosen.
- `charts/load-test-setup/` — The "load-test-setup" Helm Chart. Always copied and rendered
  with random secrets.

**A namespace is bound to its storage choice at bootstrap.** To try a different
storage, create a new namespace via `../loadtestctl/loadtestctl scaffold <new-name> <newStorage>`.

The load-test-setup chart owns all the resources deployed for a single load tests:
* the namespace (labels, AZ pinning, TTL annotation)
* the `camunda-credentials` secret
* the leader-balancer cronjob (optional, disabled by default, enabled for the `stress` scenario)
* the chaos-killer cronjob (optional, disabled by default)
* the Elasticsearch ECK custom resource (optional, disabled by default but auto-enabled when using the `elasticsearch` secondary storage, or by Optimize, when the secondary storage is not directly usable by Optimize)
* the Prometheus exporter for Elasticsearch (optional, disabled by default but auto-enabled whenever the ECK Elasticsearch resource above or OpenSearch is enabled — see [the chart's README](charts/load-test-setup/README.md#dependencies))

It is parameterized by a values file baked at scaffold time:

* `load-test-setup-values.yaml`: namespace name, author label, `deadlineDate`, topology zone.

Reruns `make install-load-test-setup` after a TTL deletion reinstall the same chart, so the orchestration OIDC secret stays in sync with `load-test-values.yaml` and you don't lose credentials.

After scaffolding, `cd` into the printed folder to configure your load test, or run `make -C <name> ...` from here.

#### Secondary storage options

You can specify a secondary storage type as the second argument:

```sh
../loadtestctl/loadtestctl scaffold my-load-test-name elasticsearch  # Default - uses Elasticsearch
../loadtestctl/loadtestctl scaffold my-load-test-name opensearch     # Uses OpenSearch
../loadtestctl/loadtestctl scaffold my-load-test-name postgresql     # Uses PostgreSQL (RDBMS)
../loadtestctl/loadtestctl scaffold my-load-test-name mysql          # Uses MySQL (RDBMS)
../loadtestctl/loadtestctl scaffold my-load-test-name mariadb        # Uses MariaDB (RDBMS)
../loadtestctl/loadtestctl scaffold my-load-test-name mssql          # Uses Microsoft SQL Server (RDBMS)
../loadtestctl/loadtestctl scaffold my-load-test-name oracle         # Uses Oracle (RDBMS)
../loadtestctl/loadtestctl scaffold my-load-test-name none           # No secondary storage
```

The `none` option runs load tests without any secondary storage, which disables Camunda exporters. This is useful for testing the core orchestration engine performance in isolation.
The Makefile also disables the data availability monitoring and the k6 `data-read` test, because they read from secondary storage.

#### ECK Elasticsearch

Elasticsearch is deployed via the [Elastic Cloud on Kubernetes (ECK) operator](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s). ECK manages the full lifecycle of the Elasticsearch cluster — node creation, configuration, scaling, and rolling upgrades — through a dedicated `Elasticsearch` [custom resource (CRD)](https://www.elastic.co/guide/en/cloud-on-k8s/current/k8s-api-reference.html). When configured with `elasticsearch.enabled=true`, the `load-test-setup` chart will deploy this custom resource.

> [!TIP]
> Reference:
> * [Deploy an Elasticsearch cluster](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s/elasticsearch-deployment-quickstart)
> * [Elasticsearch configuration](https://www.elastic.co/docs/deploy-manage/deploy/cloud-on-k8s/elasticsearch-configuration)
> * [`Elasticsearch` custom resource](https://doc.crds.dev/github.com/elastic/cloud-on-k8s/elasticsearch.k8s.elastic.co/Elasticsearch/v1) ([official doc](https://www.elastic.co/docs/reference/cloud-on-k8s/api-reference/3_4_1#elasticsearchk8selasticcov1))

The ECK operator creates a Kubernetes service named `elasticsearch-es-http` for HTTP access to the cluster. All components that connect to Elasticsearch (Camunda, Optimize, the metrics exporter) must use this service name.

The default ECK Elasticsearch configuration (defined in `charts/load-test-setup/values.yaml`) is:

|     Setting      |               Default                |
|------------------|--------------------------------------|
| Version          | 9.6.0                                |
| Node count       | 3                                    |
| CPU per node     | 7 cores                              |
| Memory per node  | 8 Gi                                 |
| JVM heap         | 3 Gi                                 |
| Storage per node | 512 Gi (`benchmark-ssd-zonal-v1`)    |
| TLS              | Disabled (HTTP API)                  |
| Authentication   | Anonymous superuser (load-test only) |

##### Local modifications

All Elasticsearch configuration options (version, node count, resources, storage, …) are exposed as values of the `load-test-setup` Helm chart — see `charts/load-test-setup/values.yaml` for the full list. The values file for your specific load test (`load-test-setup-values.yaml`) is generated by `loadtestctl scaffold` and lives at the root of your namespace folder. **This is the preferred place for local modifications** — edit `load-test-setup-values.yaml` and run `make install-load-test-setup` to apply.

To override defaults at install time without editing the file (e.g. during a one-off test), pass them via `additional_load_test_setup_configuration`:

```sh
make install additional_load_test_setup_configuration="--set elasticsearch.version=8.17.0 --set elasticsearch.count=1"
```

##### Live modifications inside Kubernetes

> [!Important]
>
> Because the Elasticsearch cluster is managed by the ECK operator, **live modifications must be made through the `Elasticsearch` custom resource**, not through the underlying StatefulSet. Changes applied directly to the StatefulSet will be overwritten by the operator on its next reconciliation loop.
>
> To inspect the current custom resource:
>
> ```sh
> kubectl -n <namespace> get elasticsearch elasticsearch -o yaml
> ```
>
> To edit the Elasticsearch cluster, edit the custom resource instead:
>
> ```sh
> kubectl -n <namespace> edit elasticsearch elasticsearch
> ```
>
> See the [reference links](#eck-elasticsearch) for more details about the available options.

#### Disabling Optimize

Optimize is enabled by default. To disable it, pass `false` as the fourth argument:

```
../loadtestctl/loadtestctl scaffold my-load-test-name elasticsearch 1 false
```

In the GitHub workflow, set the `enable-optimize` input to `false`.

### How to configure a load test

Shared baseline configuration is in `camunda-platform-values-defaults.yaml`; storage-specific overrides are in `camunda-platform-values-${secondaryStorage}.yaml` (both copied to your namespace folder).
You can also modify the Makefile to pass additional Helm arguments if needed.

#### Use different Camunda Snapshot

If you want to use your own or a different Camunda snapshot, then you could do the following.

**Build the Docker image:**

```bash
# builds the dist
mvn clean install -T1C -DskipTests -pl dist -am
# builds the a new camunda docker image
docker build --build-arg DISTBALL=dist/target/camunda-zeebe-*.tar.gz -t registry.camunda.cloud/team-zeebe/camunda:SNAPSHOT-$(date +%Y-%m-%d)-$(git rev-parse --short=8 HEAD) --target app -f camunda.Dockerfile .
# pushes the image to our container registry (requires docker login to registry.camunda.cloud)
# Zeebe team members have push access by default. If you don't have access, request it in #ask-infra.
docker push registry.camunda.cloud/team-zeebe/camunda:SNAPSHOT-$(date +%Y-%m-%d)-$(git rev-parse --short=8 HEAD)
```

Update the `camunda-platform-values-defaults.yaml` file in your namespace folder and point `orchestration.image` at the newly pushed image. `global.image` only supplies a fallback `registry`/`pullPolicy`/`pullSecrets` for components that don't set their own image — `orchestration.image` already pins its own `registry`/`repository`/`tag` (to `docker.io`/`camunda/camunda` by default), so `global.image.tag` alone has no effect here and must not be relied on.

The changes should look similar to this:

```yaml
orchestration:
  image:
    registry: registry.camunda.cloud
    repository: team-zeebe/camunda
    tag: SNAPSHOT-2024-01-15-abcd1234
```

### How to run a custom workload

You can run your own process models and payloads with the generic load test images. You do not
need to build a custom image. This is supported from 8.7 onwards.

Put the process models (`.bpmn`, `.dmn`, `.form`) and payloads (`.json`) into a folder. The
folder can be anywhere. Add a `values.yaml` to the folder. It is a Helm values file for the
`load-test-setup` chart. It sets the process, the payloads and the job types, with the files at
`/workload`:

```yaml
load-tester:
  starter:
    bpmnXmlPath: /workload/my-process.bpmn
    processId: my-process
    payloadPath: /workload/start-payload.json
    extraResources: [/workload/sub-process.bpmn, /workload/decision.dmn]
  workers:
    worker:
      jobType: task-a
      payloadPath: /workload/a.json
    worker-2:
      jobType: task-b
      payloadPath: /workload/b.json
```

Then give the folder as `workload_dir`:

```shell
make install workload_dir=/tmp/my-workload
```

The Makefile puts the files into the `load-test-workload` ConfigMap. Helm reads files only from
inside the chart, thus `kubectl` creates the ConfigMap. Every load test mounts the ConfigMap at
`/workload` in the starter and the workers. The volume is optional, so the pods start normally
without the ConfigMap.

- A ConfigMap holds at most 1 MiB. The ConfigMap also contains `values.yaml`, which does no harm.
- Values that you set with `--set`, for example in a `scenario`, override `values.yaml`.
- File names can contain only letters, digits, `-`, `_` and `.`.
- The mount uses index 0 of `global.extraVolumes` and `global.extraVolumeMounts`. Use index 1 or
  higher for other volumes.

The starter and the workers read the files only at startup. After you change a file, run
`make install-load-test-setup workload_dir=<folder>` again. Then restart the starter and each
worker deployment, for example:

```shell
kubectl -n <namespace> rollout restart deployment starter worker worker-2
```

The install reuses the values of the last install. Thus a key that you remove from `values.yaml`
keeps its old value. To go back to the default workload, create a new load test namespace.
`helm uninstall` does not delete the ConfigMap, but the namespace cleanup does.

### How to run a load test

After you set up your load test namespace and make configuration changes, you can start your load test.

To install/upgrade both the [Camunda Platform Helm](https://github.com/camunda/camunda-platform-helm) and the [Load test Helm chart](https://github.com/camunda/camunda-load-tests-helm):

```shell
make install
```

`make install` first runs `check-deadline` (fails fast if today ≥ the baked `deadlineDate` so we don't deploy into a namespace the TTL cleanup workflow is about to delete), then `install-load-test-setup` which `helm upgrade --install`s the local load-test-setup chart. The load-test-setup release creates the namespace, the `camunda-credentials` secret, the leader-balancer cronjob (only when enabled), and the Optimize indices cleanup job in a single, idempotent Helm release — so reruns after a TTL deletion reapply the same credentials and the orchestration OIDC secret stays in sync with `load-test-values.yaml`.

Or install/upgrade them separately:

```shell
# Install/upgrade the load-test-setup chart (namespace, credentials secret, leader balancer cronjob if enabled, cleanup job)
make install-load-test-setup

# Install/upgrade the Camunda Platform
make install-platform

# Install/upgrade the load test (starter, worker, etc.)
make install-load-test
```

To bump the deadline of an existing namespace without re-scaffolding, edit `deadlineDate` in `load-test-setup-values.yaml` (single source of truth — `check-deadline` reads it directly) and reinstall the load-test-setup chart:

```sh
make install-load-test-setup
```

The load-test-setup chart can deploy a leader balancing cronjob that runs every 10 minutes to rebalance cluster leaders. It is off by default, so the long running tests run without it, and the `stress` scenario (regression and performance tests) turns it on.

#### Optional chaos-killer

The load-test-setup chart can optionally deploy a chaos-killer CronJob. When enabled, it lists all
pods in the namespace, expands a space-separated list of shell glob patterns, and deletes **one
random matching pod per run**.

- Default schedule: hourly (`0 * * * *`)
- Default target patterns: `camunda-* elastic-* postgresql-*`
- Default state: disabled

Enable via the `chaos` variable or the convenience shortcuts:

```sh
make install chaos=true     # enable chaos with any install target
make install-chaos          # shorthand for the above
make install-stable-chaos   # stable VMs + chaos
```

To override the default schedule or target patterns, pass them via `additional_load_test_setup_configuration`:

```sh
make install chaos=true \
  additional_load_test_setup_configuration="--set chaosKiller.schedule='*/15 * * * *' \
  --set chaosKiller.targetPatterns='camunda-* elastic-* postgresql-*'"
```

To preview the rendered manifests before installing:

```sh
make template-load-test-setup-chaos
```

In the GitHub workflow, set the `enable-chaos` input to `true`.

#### Optional PostgreSQL connection pooling (PgBouncer)

For `secondary_storage=postgresql`, each broker pod opens one connection pool per physical
tenant, so client connections to Postgres scale as (broker pods x physical tenants) and can
exceed Postgres's default `max_connections` under a large fleet (e.g. 10 brokers x 10
tenants). Enabling this option deploys a CNPG `Pooler` (PgBouncer, transaction-pooling mode)
in front of the PostgreSQL cluster and points Camunda's JDBC URL at it instead of the
cluster's `-rw` Service — see [Connection pooling
(PgBouncer)](charts/load-test-setup/README.md#connection-pooling-pgbouncer) for the full
rationale.

This is opt-in and off by default; only supported with `secondary_storage=postgresql`.
Pass `--use-pgbouncer` to `loadtestctl scaffold` when scaffolding the namespace:

```sh
../loadtestctl/loadtestctl scaffold <namespace> postgresql 1 true --use-pgbouncer
```

#### Optional physical tenants (pt1..ptN)

A load test can exercise **N extra physical tenants** (`pt1`, `pt2`, ..., `ptN`) alongside the
default tenant, all sharing the namespace's `secondary_storage` and isolated from it and from each
other:

- **rdbms** (`postgresql`, `mysql`, `mariadb`, `mssql`, `oracle`): shared database, isolated by table
  prefix (`DEFAULT_`, `PT1_`, `PT2_`, ...).
- **elasticsearch** / **opensearch**: shared cluster, isolated by index prefix (`default-`, `pt1-`,
  `pt2-`, ...).
- **none**: no storage layer to isolate — this still exercises broker/engine/REST-routing-level
  physical-tenant isolation without a storage layer to configure.

This is supported starting from `stable-810` only.

```sh
make install physical_tenant_count=3 secondary_storage=postgresql scenario=typical
```

When `physical_tenant_count > 0`, the Makefile:

- Generates `camunda-platform-physical-tenants.yaml` (see `generate-physical-tenant-values.sh`) —
  the storage prefixes above, plus per-tenant orchestration-client authorizations (the same grants
  the default tenant has: `CREATE` on `RESOURCE`, `CREATE_PROCESS_INSTANCE`/`UPDATE_PROCESS_INSTANCE`/
  `READ_PROCESS_INSTANCE`/`READ_PROCESS_DEFINITION` on `PROCESS_DEFINITION`, `CREATE` on `MESSAGE`) and
  OIDC provider assignment — and layers it on top of the plain storage values.
- Renders the `starter`/`worker` from the same chart, values, scenario and **image** as the default
  tester, renames them to `starter-pt<i>`/`worker-pt<i>`, and applies them — looped over `pt1..ptN`.
  Each tester gets a `CAMUNDA_CLIENT_PHYSICAL_TENANT_ID=pt<i>` env var, which routes both gRPC and
  REST traffic to that tenant, so no per-tenant secret or address override is needed.

A second Helm release per tenant is not used because the `camunda-load-tests` subchart hardcodes the
`starter`/`worker` resource names, which would collide in the same namespace. This also means each
extra tenant gets its own starter/worker deployment set, not a shared pool that scales work across
tenants.

In the GitHub workflow, set the `physical-tenant-count` input (with `secondary-storage-type` set to
the storage you want all tenants to share).

By default every tenant runs the scenario's rate. To give tenants different traffic, pass
`physical_tenant_profiles`: a space-separated list of `<starter-rate>[:<worker-replicas>]` entries, the
i-th applying to `pt<i>`. A tenant without an entry keeps the scenario defaults, and the default tenant
is configured through the usual load test flags.

```sh
# pt1 saturates, pt2 is heavy, pt3 is quiet
make install physical_tenant_count=3 physical_tenant_profiles="150:6 50:2 5:1" scenario=stress
```

The [`Camunda physical tenants load test`](../../.github/workflows/camunda-physical-tenants-load-test.yml)
workflow builds these profiles from the cluster capacity: every tenant runs at a multiple of its
allowance (its weighted share of the capacity), and saturating tenants offer more than the whole
cluster can process. It deploys the mixed scenario of the noisy neighbour epic. Run it with
`saturating-tenant-count: 0` for the reference without a noisy neighbour, and with the same inputs for
every build you compare. The job summary lists the rate of every tenant. To preview the profiles
without deploying, see [`loadtestctl physical-tenants profiles`](../loadtestctl/README.md#physical-tenants).

Set `tenant-count` to change the total number of tenants, including the default tenant. The default
is 10. Set `broker-count` to change the number of brokers from 3. For fewer than 3 brokers, set
`orchestration.replicationFactor` in `platform-helm-values` to no more than the broker count. For a
single-tenant run, set both `tenant-count: 1` and `saturating-tenant-count: 0`.

Verify the tenants receive writes — for rdbms, table names fold to the RDBMS's default identifier
case (e.g. Postgres lowercases unquoted identifiers):

```sh
kubectl exec -n <namespace> postgresql-0 -- env PGPASSWORD=camunda \
  psql -U camunda -d camunda -c "
SELECT 'default' AS tenant, COUNT(*) FROM default_process_instance
UNION ALL SELECT 'pt1', COUNT(*) FROM pt1_process_instance;"
```

For elasticsearch/opensearch, check indices named `default-*`/`pt1-*` etc. instead.

This will deploy the full Camunda Platform (including `orchestration cluster`, `elasticsearch`, `optimize`, `connectors`, `identity` and `keycloak`) and load test applications (e.g. `starter` and `worker`).

##### Broker memory for physical tenants

The physical-tenants workflow's `broker-memory` input sets both the request and limit per broker.
It defaults to `12Gi` for the 10-tenant scenario and its reference runs. Extra
`platform-helm-values` are applied afterward. Manual `make install` runs retain the `4Gi` baseline;
use `additional_platform_configuration` to override both memory values together.

For a custom topology, budget at least 320 MiB of container memory per partition on the busiest
broker. This gives RocksDB its 32 MiB minimum per partition when its budget is 10% of container
memory. With 10 tenants, 3 partitions per tenant, replication factor 3, and 3 brokers, each broker
hosts 30 partitions and needs about 9.4 GiB before headroom. Check the target node pool's
allocatable memory before increasing the request.

##### Sizing for extra tenants (elasticsearch/opensearch)

Each extra tenant with its own index prefix adds a full set of Camunda's indices to the cluster.
`physical_tenant_count` does not auto-scale the ES/OS node count — if you're pushing past a couple of
tenants, watch the per-node shard limit and bump the cluster size yourself via the existing
`load-test-setup-helm-values` workflow input (or directly on `make install`):

```sh
make install physical_tenant_count=3 secondary_storage=elasticsearch \
  additional_load_test_setup_configuration="--set elasticsearch.count=5"
```

`elasticsearch.count` (ECK custom resource, default 3) is defined in
`charts/load-test-setup/values.yaml`; the `opensearch` subchart has its own replica value under the
same file. As a rough starting point, plan for one additional node per 2-3 extra tenants at the
default shard settings — reduce further if you also raise the shard/replica counts in the platform
values.

#### Optional dual region cluster

A load test can run as **one zone-aware cluster spread over two namespaces**, `<name>-ra` and
`<name>-rb`, to exercise cross-namespace replication and Elasticsearch export between regions.
Each namespace is scaffolded and installed like a normal load test (3 brokers, its own Elasticsearch);
the settings that join them come from static fragments in the version's `values/` folder
(`camunda-platform-values-dual-region.yaml` and `camunda-platform-values-dual-region-*.tmpl.yaml`), copied into the
namespace folder like its other values files, as they are written for the chart of that version. The `.tmpl.yaml` files hold `${...}` placeholders that `make` fills in with `envsubst`, the other file is used as is. Any scenario works
(`realistic`, `typical`, `stress`, …): the load generators run in region A and drive the whole cluster.

```sh
# the namespaces are scaffolded one by one, the same way as for a single namespace
# enable Optimize (4th argument), and pin the regions to different zones, as the hashed zones of
# two names can be the same
../loadtestctl/loadtestctl scaffold --availability-zone europe-west1-b c8-demo-ra elasticsearch 1 true
../loadtestctl/loadtestctl scaffold --availability-zone europe-west1-c c8-demo-rb elasticsearch 1 true

make -C c8-demo-ra install dual_region=true
make -C c8-demo-rb install dual_region=true
```

Region A runs the load generators and, where the scenario enables it (`stress`), the leader balancer
for the whole cluster. Region B starts without the load tester, the k6 tests and the leader balancer.
To turn them on, pass e.g. `additional_load_test_configuration="--set k6.tests.default.enabled=true"`.

The install order doesn't matter. Each partition has half its replicas in each region and needs a
majority of them, so no partition elects a leader, and nothing is processed or exported, until
both namespaces run.

`dual_region=true` takes no other input. The namespaces must be named `<cluster name>-ra` (region A)
and `<cluster name>-rb` (region B): the suffix selects the half, each namespace finds the other by
name, and the cluster name, identical in both (brokers only join their own), is the name without it.

With `dual_region=true` the Makefile layers two things on top, following the documented
[zone-aware Helm setup](https://docs.camunda.io/docs/self-managed/deployment/helm/configure/multi-region-zone-awareness/):

- `camunda-platform-values-dual-region.yaml`, passed with `-f`, plus `--set` for the local zone and the shared
  cluster name: the platform chart's own `orchestration.partitioning` (zone-aware scheme, one zone
  per namespace). The chart derives the cluster size, replication factor and the namespace-qualified
  advertised host from it, and names the broker StatefulSet `camunda-<zone>`, so the pods are
  `camunda-region-a-0`, …. The `camunda` and `camunda-gateway` services keep their names.
- `camunda-platform-values-dual-region-override.yaml`, assembled from the other `camunda-platform-values-dual-region-*.tmpl.yaml` fragments
  (namespaces and the history and retention blocks of the defaults file substituted in) and passed
  as `application-override.yml`: what the chart
  leaves to the user for a cluster spanning more than one zone. That is the initial contact points
  (every broker of both zones, e.g. `camunda-region-a-0.camunda-region-a.<namespace>.svc`) and, with `secondary_storage=elasticsearch`, one Camunda
  exporter per region (`camundaregiona`, `camundaregionb`) in place of the autoconfigured one. Each
  exporter id writes to the same Elasticsearch on every broker, so both regions get every record
  and a leadership change between regions never resumes an exporter against the other
  Elasticsearch. `scenario=stress` sets its consistency checks through the same `application-override.yml`
  slot, so with `scenario=stress` this file also carries those overrides; other scenarios don't touch it.

Optimize is optional. With `enable_optimize=true` in both namespaces it runs in region A only, as the
[dual-region docs](https://docs.camunda.io/docs/self-managed/concepts/multi-region/dual-region/#deploy-the-management-platform-in-a-single-region)
deploy it in a single region next to the cluster: region B skips the Optimize deployment, and the
brokers of both regions export the `zeebe-record` indices to region A's Elasticsearch, which
Optimize reads. The chart does not enable that exporter for a cluster spanning two regions, so the
generated override adds it. Optimize is unavailable while region A is down, as the docs describe.
Without Optimize that exporter is not generated.

Limits: `secondary_storage=elasticsearch` or `none` only, no physical tenants, and
`main`/`stable-810` only (the versions with `camunda-platform-values-dual-region.yaml`: the zone-aware chart values need chart v15). The
brokers only become ready once both namespaces are installed.

In the GitHub workflow, set the `dual-region` input of `camunda-load-test.yml`. It deploys
`c8-<name>-ra` and `c8-<name>-rb`, with the load generators and the leader balancer in region A only.
Delete both namespaces with `camunda-delete-load-test.yml`, one run per namespace; the TTL cleanup handles
each one on its own.

### Running specific scenarios

By default, `make install` uses the load test chart's own defaults (no workload profile applied).
To run a specific workload profile, use one of the named targets:

```sh
make latency   # 1 instance/s, 1 worker — low-throughput, useful for latency measurements
make typical   # 50 instances/s, 6 workers, typical_process BPMN
make realistic # Realistic multi-instance benchmark (values from camunda-load-tests-helm)
make stress    # 300 instances/s (650 with secondary_storage=none), stress regression test at the SLO load, also disables consistency check overhead
make archiver  # Multi-instance archiver scenario (no workers)
```

You can also pass `scenario=` directly to combine with additional overrides:

```sh
make install scenario=stress additional_platform_configuration="--set orchestration.resources.limits.memory=4Gi"
```

For stable (non-spot) VMs, use `install-stable` with the `scenario=` variable:

```sh
make install-stable scenario=stress
```

To inspect the resolved flags without running any Helm commands:

```sh
make print-scenario scenario=stress
```

To render Helm templates for inspection:

```sh
make template scenario=stress          # renders platform manifests
make template-load-test scenario=stress  # renders load test manifests
```

### Accessing Services

Benchmark clusters have authentication enabled. Logging into Operate, Tasklist and Admin webapps requires both Camunda and Keycloak reachable locally so that the SSO redirect works.

[`loadtestctl open`](../loadtestctl/README.md#open) port-forwards the app and Keycloak, copies the `demo` password to the clipboard and opens the browser. It uses the namespace of the current `kubectl` context, or `--namespace`:

```sh
loadtestctl open operate   # or tasklist, optimize
```

Log in with user `demo` and the password from the clipboard.

To do it by hand, port-forward `svc/camunda-gateway 8080:8080` and `svc/keycloak 18080:18080`, read the password from the `identity-firstuser-password` key of the `camunda-credentials` secret, and open <http://localhost:8080>.

#### Browser login on physical-tenant runs

When `physical_tenant_count > 0`, Keycloak uses the hostname `keycloak` and not `localhost`. The
brokers must reach the token issuer from inside the cluster, and `localhost` in a broker pod is the
pod itself. The SSO redirect therefore sends your browser to `http://keycloak:18080`, and your
browser must resolve `keycloak` to `127.0.0.1` (the port-forward).

Start Chrome or Chromium with a host-resolver rule. This needs no root access and affects only this
browser instance:

```sh
google-chrome --user-data-dir=/tmp/pt-sso --host-resolver-rules="MAP keycloak 127.0.0.1"
```

Run `loadtestctl open <app> --no-browser` and open the printed URL in that browser, as the command would otherwise open your default one.

For other browsers, add this line to `/etc/hosts`:

```text
127.0.0.1 keycloak
```

#### Keycloak admin credentials

The Keycloak admin console user is `admin` (or whatever `keycloak.adminUser.username` is set to). Its password is generated the same way as every other credential in this chart (see [Where credentials come from](#where-credentials-come-from)) and stored under the `identity-keycloak-admin-password` key:

```sh
kubectl -n <namespace> get secret camunda-credentials -o jsonpath="{.data.identity-keycloak-admin-password}" | base64 --decode
```

#### Using c8ctl (CLI access)

To use [c8ctl](https://github.com/camunda/c8ctl) against the cluster, port-forward the REST gateway and Keycloak, then export the credentials from the namespace secrets:

```sh
export NAMESPACE="..."
kubectl -n $NAMESPACE port-forward svc/camunda-gateway 8080:8080 &
kubectl -n $NAMESPACE port-forward svc/keycloak 18080:18080 &

export CAMUNDA_BASE_URL=http://localhost:8080
export CAMUNDA_OAUTH_URL=http://localhost:18080/auth/realms/camunda-platform/protocol/openid-connect/token
export CAMUNDA_CLIENT_ID=orchestration
export CAMUNDA_CLIENT_SECRET=$(kubectl -n $NAMESPACE get secret camunda-credentials \
  -o jsonpath='{.data.orchestration-security-authentication-oidc-secret}' | base64 --decode)
export CAMUNDA_TOKEN_AUDIENCE=orchestration-api
```

Verify the connection:

```sh
c8 list pd
```

### How to clean up a load test

When you're done, run `make clean` from inside the namespace folder:

```sh
cd c8-my-load-test-name
make clean
```

This uninstalls the Helm releases (Camunda Platform + load test + load-test-setup, the latter including the Prometheus Elasticsearch exporter subchart when enabled), removes any secondary-storage chart/PVCs, and finally `kubectl delete namespace --ignore-not-found --wait` to drop the namespace itself. The namespace delete waits for finalization (can take a few minutes for a full load test) so that an immediate `make install` afterwards doesn't race a still-terminating namespace.

The local namespace folder is left in place — keep it if you may want to recreate the namespace later (`make install` will reinstall the load-test-setup chart, which recreates the namespace and credentials secret), or `rm -rf c8-my-load-test-name` from `load-tests/setup/` if you're truly done.

To remove all local folders whose namespace no longer exists, run `./cleanupStaleFolders.sh` from `load-tests/setup/` (dry run) and add `--delete` to remove them.

## Running on stable VMs

By default, load tests deploy onto preemptible (spot) GKE nodes — defined inline
in `camunda-platform-values-defaults.yaml`. To deploy onto the stable (non-spot) nodepool
instead, use `make install-stable`. This applies `values-stable.yaml` on top of
the platform values, swapping the orchestration `nodeSelector` and tolerations
to target the `benchmark-n2-standard-8-stable` nodepool.

```sh
# Deploy the Camunda Platform on stable nodes
make install-stable

# Spits out the rendered templates targeting stable nodes
make template-stable
```

Stable VMs are useful for observing long-term behaviour (memory leaks, drift
under steady load) that preemptible VMs don't expose because they're cycled
out by GCP every ~24h.

The `clean` job works regardless and cleans up both the platform and load-test deployments.

## Helm Chart Version Management

The Camunda Platform Helm Chart version pinned in each versioned setup folder is tracked and
automatically updated by [Renovate](https://docs.renovatebot.com/). A custom regex manager in
`.github/renovate/team-reliability-testing.json5` reads a structured annotation comment
immediately before each `camunda_platform_helm_chart_version` in
[`versions.py`](../loadtestctl/src/loadtestctl/scaffold/versions.py), the version table of
`loadtestctl scaffold`.

### Annotation format

```python
# renovate: version=<tag-prefix>
camunda_platform_helm_chart_version="<chart-version>",
```

The `version=` value must match the GitHub tag prefix used in the
[`camunda/camunda-platform-helm`](https://github.com/camunda/camunda-platform-helm) repository.
Tags follow the pattern `<tag-prefix>-<chart-version>`, for example
`camunda-platform-8.9-14.4.1`.

### Update rules

- **`main`**: Renovate opens PRs for all version types (including pre-releases such as `-alpha`).
- **`stable/*` branches**: Renovate opens PRs for patch updates only.

In any case, Renovate will try to keep the Camunda Platform Helm Chart to the
latest available version for the related Camunda version.

### Adding a new versioned folder

When adding a versioned setup folder for a new stable branch (e.g. `stable-8X/`):

1. Add a `SetupVersion` entry for it to
   [`versions.py`](../loadtestctl/src/loadtestctl/scaffold/versions.py), with the annotation
   comment immediately above its `camunda_platform_helm_chart_version`:

   ```python
   SetupVersion(
       name="stable-8X",
       # renovate: version=camunda-platform-8.X
       camunda_platform_helm_chart_version="a.b.c",
   ),
   ```
2. The `camunda_platform_helm_chart_version` value should match the actual Helm
   Chart version for that specific Camunda version.

There should not be any need to update the Renovate configuration when a new version is added.

## Load testing Camunda SaaS

_You need a Kubernetes Cluster at your disposal to run the load test itself, which then connects to your Camunda SaaS Cluster._

```sh
./newCloudLoadTest.sh <namespace> [ttl_days]
```

Similar to `loadtestctl scaffold`, it will create a new Kubernetes namespace and a new folder with the given name.
The namespace gets a `deadline-date` label (`ttl_days` from today, default 1), and the daily TTL cleanup workflow (04:00 UTC, benchmark cluster only) deletes it on that date.
To keep it longer, run `kubectl label namespace <namespace> deadline-date=<YYYY-MM-DD> --overwrite`, with the day after the last day you need it.
Afterwards, we can deploy our load test applications (via the [Load Test Helm Chart](https://github.com/camunda/camunda-load-tests-helm)).

Before doing that, you need to provide the Camunda SaaS credentials for the cluster you want to test. The `newCloudLoadTest.sh` script has already created a `credentials.txt` file inside the newly created namespace folder.

Download the Camunda SaaS credentials (the file containing the required environment variables) and either copy its contents into the generated `credentials.txt` file or replace `credentials.txt` with the downloaded file (keeping the filename `credentials.txt`).

Once `credentials.txt` contains the correct SaaS environment variables, you can run the following Makefile command from inside the namespace folder:

```sh
make install-load-test
```

### Running specific scenarios

By default, we will run an artificial load against the configured SaaS cluster. If you want to change this to some more realistic or typical workload, you can use the following targets.

```sh
# Run typical workload, with 10 tasks
make typical

# Run a realistic workload with multi-instance call activities, etc.
make realistic
```

