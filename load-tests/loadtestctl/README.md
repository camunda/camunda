# Load test control

`loadtestctl` is a helper CLI for controlling and operating on load tests. Example use cases include extracting and aggregating metrics from load tests, opening dashboards, reviewing logs, obtaining authentication details, and more.

## Setup

This project uses the [`uv` package manager](https://docs.astral.sh/uv/).

To install it, run the following (see [the official installation guide](https://docs.astral.sh/uv/getting-started/installation/) for more options):

```bash
curl -LsSf https://astral.sh/uv/install.sh | sh
uv --version
```

The project dependencies are declared in [`pyproject.toml`](pyproject.toml) and locked
in [`uv.lock`](uv.lock). Keep `uv.lock` committed so local runs and CI use the same
resolved dependency graph.

## Usage

[`loadtestctl`](loadtestctl) runs the CLI in its own `uv` project and works from any directory, so callers do not need `uv run`. The examples assume the current directory is `load-tests/loadtestctl`; put it on the `PATH` to drop the `./`.

```bash
./loadtestctl --help
```

## Features

### verify

`loadtestctl verify` checks that a deployed load test is up and running: the Camunda platform and load test client pods are ready, the k6 tests (if any) are healthy, the client is connected to the gateway, and k6 reports metrics to Prometheus.

```bash
./loadtestctl verify <namespace> [options]
```

It needs `kubectl` access to the cluster. Progress is logged to stderr and the exit code is `0` on success and `1` on failure. The result is `status=success` or `status=failure`. It is printed to stdout, or appended to the file given with `--result-file`, for example `$GITHUB_OUTPUT` in GitHub Actions. See `--help` for the timeouts and the Prometheus options.

Prometheus defaults to `http://localhost:9090` without authentication, for example through `kubectl port-forward -n monitoring svc/kube-prometheus-stack-prometheus 9090:9090`. Use `--prometheus-url`, `--prometheus-user` and `--prometheus-password` for a remote one.

Every option can also be set through an environment variable named `LOADTESTCTL_VERIFY_<OPTION>`, for example `LOADTESTCTL_VERIFY_WAIT_TIMEOUT`. The Prometheus options are read from `LOADTESTCTL_PROMETHEUS_URL`, `LOADTESTCTL_PROMETHEUS_USER` and `LOADTESTCTL_PROMETHEUS_PASSWORD`, which the workflow sets. A flag on the command line overrides the variable. `./loadtestctl verify --help` lists the variable next to each option.

### prometheus

`loadtestctl prometheus` port-forwards the load-test Prometheus (`kubectl port-forward`) until you press Ctrl-C. It requires `kubectl` on the `PATH` with the load-test cluster as current context.

```bash
./loadtestctl prometheus
```

Options (see `./loadtestctl prometheus --help` for environment variables):

- `-n`, `--namespace <ns>`: namespace of the Prometheus service. Default: `monitoring`.
- `-s`, `--service <name>`: Prometheus service name. Default: `kube-prometheus-stack-prometheus`.
- `-p`, `--local-port <port>`: local port to listen on. Default: `9090`, which matches the `report` default endpoint.

### report

`loadtestctl report` builds a wide report for one load-test namespace by querying
Prometheus. It emits JSON for structured processing and CSV or TSV for spreadsheet
imports.

```bash
./loadtestctl report <namespace> [options]
```

Common options:

- `-d`, `--duration-seconds`, `--duration <sec>`: query window duration. Default: `600`, or derived
  from `--start` and `--end` when both are given.
- `-r`, `--rate-interval`, `--rate <dur>`: short Prometheus rate interval for dashboard-style rollups.
  Default: `5m`.
- `-s`, `--sample-step`, `--step <dur>`: sample resolution for window summaries. Default: `1m`.
- `-q`, `--queries <path>`: YAML query file path. Default: packaged
  `report-queries.yaml`.
- `--start <time>` and `--end <time>`: start and end of the reporting window as an RFC3339 or
  Unix timestamp. The end must not be in the future. Any two of start, end and duration determine
  the window:
  - neither: the window ends now and starts `--duration-seconds` earlier.
  - `--start` only: the end is the start plus `--duration-seconds`.
  - `--end` only: the start is the end minus `--duration-seconds`.
  - both: the duration is derived, and `--duration-seconds` cannot be combined with them.
- `-e`, `--prometheus-url <url>`: Prometheus base URL. Default: `http://localhost:9090`.
- `-u`, `--prometheus-user <user>` and `-p`, `--prometheus-password <password>`: basic auth credentials for Prometheus.
- `-f`, `--format json|csv|tsv`: output format. Default: `json`.
- `--no-header`: omit the CSV or TSV header row for direct spreadsheet row pasting.
- `--missing-value <value>`: placeholder for missing CSV or TSV metrics. Default:
  `NaN`.
- `-o`, `--output <path>`: write the report to a file.

#### Environment variables

Every option can also be set through an environment variable named
`LOADTESTCTL_REPORT_<OPTION>`, for example `LOADTESTCTL_REPORT_DURATION_SECONDS`. The Prometheus
options are read from `LOADTESTCTL_PROMETHEUS_URL`, `LOADTESTCTL_PROMETHEUS_USER` and
`LOADTESTCTL_PROMETHEUS_PASSWORD`, which `loadtestctl verify` shares.
A flag on the command line overrides the variable, and an empty variable counts as unset. Prefer
`LOADTESTCTL_PROMETHEUS_PASSWORD` over `--prometheus-password`, because command line
arguments are visible in the process list and the shell history. `./loadtestctl report
--help` lists the variable next to each option.

#### Examples

Port-forwarded Prometheus, JSON:

```bash
cd load-tests/loadtestctl
# terminal 1: keep the port-forward running
./loadtestctl prometheus
# terminal 2
./loadtestctl report c8-ck-baseline-20260814 --duration-seconds 1800
```

Exact historical window, TSV row ready to paste into a spreadsheet:

```bash
./loadtestctl report c8-ck-baseline-20260814 \
  --start 2026-08-14T10:00:00Z \
  --duration-seconds 1800 \
  --format tsv --no-header
```

Use `--missing-value null` if your spreadsheet should show `null` instead of `NaN` for
missing metrics.

8.7-style Zeebe broker plus Zeebe Gateway layout:

```bash
./loadtestctl report c8-ck-base-8736-endurance \
  --queries report-queries-stable-87.yaml \
  --start 2026-08-12T09:00:00Z \
  --duration-seconds 79200 \
  --format tsv --no-header
```

CI monitor ingress with basic auth:

```bash
LOADTESTCTL_PROMETHEUS_PASSWORD="$PROM_PASS" ./loadtestctl report c8-ck-baseline-20260814 \
  --duration-seconds 1800 \
  --prometheus-url https://ci-monitor.benchmark.camunda.cloud \
  --prometheus-user "$PROM_USER" \
  --format csv > /tmp/load-test-report.csv
```

#### Queries

##### Query selection

Use `--queries` to select a YAML query file. The default is the packaged
[`report-queries.yaml`](src/loadtestctl/report/report-queries.yaml), which covers the
current Camunda 8.8+ orchestration cluster layout plus common metrics.

The package also includes
[`report-queries-stable-87.yaml`](src/loadtestctl/report/report-queries-stable-87.yaml)
for the Camunda 8.7 Zeebe broker and gateway layout. Select it with:

```bash
./loadtestctl report c8-ck-base-8736-endurance \
  --queries report-queries-stable-87.yaml
```

[`report-queries-comparison.yaml`](src/loadtestctl/report/report-queries-comparison.yaml)
holds the nine metrics that the daily load test results and the PR load test comparison
use. Its keys match the metric names in `docs/scripts/optimal.json`.

Custom files use the same top-level `queries:` schema.

The custom file case is useful when a report needs its own column set or custom PromQL queries.

##### Output shape

CSV and TSV column order follow the selected query file. The packaged query sets are
laid out for spreadsheet imports:

1. namespace and Docker image
2. cluster size
3. Camunda or Zeebe resources
4. secondary-storage resources
5. throughput
6. latency
7. backlog

Metrics that Prometheus does not return stay visible as `null` in JSON and `NaN` in CSV or TSV
by default.

##### Time windows and sampling

Three options control different time ranges when a query summarizes values across the
report window:

```text
Report window: 30 minutes                         --duration-seconds
|
+-- evaluate every 1 minute                       --sample-step
|   +-- at 10:01, calculate rate over 09:56-10:01 --rate-interval
|   +-- at 10:02, calculate rate over 09:57-10:02
|   `-- ...
|
`-- summarize approximately 31 values with p50, p99, or an average
```

- `--duration-seconds` defines the complete period summarized by the report.
- `--sample-step` controls how often a subquery evaluates an expression within that
  period. A smaller step preserves more temporal detail but requires more Prometheus
  computation.
- `--rate-interval` is the lookback used by `rate()` to calculate one value from a
  counter. It is not the sampling frequency. A longer interval produces a smoother
  rate, while a shorter interval reacts faster but must still contain enough Prometheus
  scrape samples.

Raw gauges can be summarized directly from their Prometheus scrape samples. Calculated
gauge expressions, such as partition backlog, use `--sample-step` to evaluate the
expression repeatedly. Counter queries either calculate one rate over the complete
report window or, for time summaries, calculate rates over `--rate-interval` and use
`--sample-step` to evaluate them across the report window.

The rate interval and sample step may be equal. This produces mostly non-overlapping
rate observations and reduces query cost, but a long interval then produces fewer
observations for p50 or p99. The defaults calculate a five-minute moving rate every
minute, combining a stable rate with finer temporal resolution.

##### Packaged query semantics

The report window ends with `--start` plus `--duration-seconds`, which is now when `--start` is omitted.

Different column types use that window differently:

- Label columns, such as `namespace` and `docker_image`, read labels from series
  present during the window. This keeps deleted namespaces reportable while the
  historical series remains in Prometheus retention.
- Resource gauges, such as pod counts, CPU limits, memory limits, disk capacity, disk
  usage, heap, and RSS, use a max over the window so a restart or deleted namespace does
  not hide the value.
- CPU usage p50 and p99 calculate rates over `--rate-interval`, evaluate them every
  `--sample-step`, and summarize those values with `quantile_over_time`.
- Average-rate columns, such as throughput, CPU throttling, write IOPS, backpressure,
  calculate each rate over `--rate-interval` and average evaluations taken every
  `--sample-step`.
- Backlog columns do not use `--rate-interval`. They evaluate derived gauge differences
  every `--sample-step` and average those values across the report window.
- Backpressure and backlog first pick the highest partition value at each sample, then
  average those sampled maxima over the window.
- Columns computed from seconds-denominated histograms but labeled in milliseconds,
  such as `ProcLat p50 (ms)`, multiply the PromQL result by `1000`.

##### Query file schema

Each query entry is one report column, in emission order. The order controls the JSON
key order and the CSV or TSV column order.

Fields:

- `key`: machine key, used as the JSON `metrics` object key and to preserve column
  order in CSV or TSV output.
- `description`: human-readable explanation of what the column measures.
- `header`: human column label for CSV or TSV output.
- `query`: PromQL query evaluated against Prometheus.
- `valueLabel`: Prometheus label to extract instead of the sample value. Optional.

Packaged YAML entries keep the field order `key`, `description`, `header`, then
`valueLabel` when needed, then `query`.

##### Query substitutions

Variables are substituted in the raw query file before YAML decoding:

- `$NAMESPACE`: exact load-test namespace, for example `c8-ck-baseline-20260814`.
- `$DURATION_S`: report window duration with an `s` suffix, for example `600s`.
- `$RATE_INTERVAL`: `--rate-interval` lookback used when calculating counter rates.
- `$SAMPLE_STEP`: `--sample-step` evaluation resolution used by subqueries, for example
  in `quantile_over_time` or `avg_over_time`.

### physical-tenants

Preview the starter rate and worker count for each tenant before deployment:

```bash
./loadtestctl physical-tenants profiles --tenant-count 10 --saturating-tenant-count 1
```

The [physical tenants workflow](../../.github/workflows/camunda-physical-tenants-load-test.yml)
uses this command in its prepare job. The existing install workflow still deploys the test.
Run `./loadtestctl physical-tenants profiles --help` for sizing inputs and CI output options.

After the run has warmed up, query Prometheus for per-tenant load, fairness, latency, and export
lag. With `./loadtestctl prometheus` running in another terminal:

```bash
./loadtestctl physical-tenants report c8-my-test --duration 900 \
  --reference c8-my-test-reference --output report.md --json report.json
```

Omit `--reference` to report on one run. For historical runs, set `--end` and, if the reference
window ends at a different time, `--reference-end`. The command uses the same
`LOADTESTCTL_PROMETHEUS_*` connection settings as `report`. See the
[metrics reference](../docs/noisy-neighbour-metrics.md) for queries and how to interpret the results.

### open

`loadtestctl open` port-forwards a web app of a load test together with Keycloak, prints the login and opens the browser. It runs in the foreground until Ctrl-C.

```bash
./loadtestctl open <optimize|identity|operate|tasklist> [-n <namespace>] [--no-browser] [--show-password]
```

- Keycloak is always forwarded on `localhost:18080`, as the OIDC redirect URIs are fixed to it. Optimize uses `localhost:8083`, Identity `localhost:8084`, Operate and Tasklist `localhost:8080`. Two load tests therefore cannot be open at once.
- The namespace defaults to the one of the current `kubectl` context, `--namespace` overrides it.
- The user is `demo`. The password comes from the `camunda-credentials` secret and is copied to the clipboard (`wl-copy`, `xclip` or `pbcopy`). Without a clipboard the command to read it is printed, and `--show-password` prints it.
- The service names and ports are those of 8.8 and later, 8.7 has separate Operate and Tasklist services.
- Optimize shows `No static resource for request '/'` when its image was built without the frontend (`build-frontend=false`, the dispatch default).

### profile

`loadtestctl profile` profiles the Java process of a pod with [async-profiler](https://github.com/async-profiler/async-profiler) and copies the HTML flame graph to a local directory. It uses the current `kubectl` context and namespace.

```bash
./loadtestctl profile <pod> [--event cpu|wall|alloc] [--duration <sec>] [--prefix <prefix>] [--output-dir <dir>] [--profiler-options <flags>]
```

- It copies `asprof` and `libasyncProfiler.so` (async-profiler 4.0, downloaded on demand) into the data directory of the pod, `/usr/local/camunda/data`, or `/usr/local/zeebe/data` on older images. A profiler already on the pod is reused.
- It profiles the only process whose command contains `java`, for `--duration` seconds (default `100`), and fails if there is none or more than one.
- `--event` is `cpu` (default), `wall` or `alloc`. `wall` always adds `-t` to split the profile by thread.
- `--profiler-options` passes [additional async-profiler flags](https://github.com/async-profiler/async-profiler/blob/master/docs/ProfilerOptions.md), split like a shell command line, for example `--profiler-options "--minwidth 0.5 --title 'My title'"`.
- The report is `<output-dir>/<prefix><event>.html`, by default `profiling/flamegraph-cpu.html`. On success `report=<path>` is printed to stdout; progress goes to stderr. The exit code is `0` on success and `1` on failure.
- The profiler and the report are removed from the pod afterwards, also when profiling fails. A failed cleanup only logs a warning.
- Every option can also be set through `LOADTESTCTL_PROFILE_<OPTION>`. The duration and the output directory are also read from `PROFILING_DURATION` and `OUTPUT_DIR`, the variables of the script it replaces.

async-profiler allows one session per JVM and the files on the pod have fixed names, so do not profile the same pod twice at the same time.

## Development

### Test

Format Python files:

```bash
make format
```

Run mypy type checks:

```bash
make type-check
```

Run mypy, Ruff linting, and formatting checks:

```bash
make lint
```

Run the unit tests:

```bash
make test
```

Run the same target CI uses:

```bash
make check
```

