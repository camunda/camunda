# Scripts

This folder contains several scripts we wrote to test or debug things.

## Choosing a language for new tooling

- **Shell**: thin wrappers and glue only: minimal branching, no assembly of structured data.
  Fine for orchestrating existing CLIs (`kubectl`, `curl`, `jq`).
- **Python**: the default for non-trivial operational/reporting scripts: anything that reads or
  writes JSON/YAML/CSV/TSV, talks to HTTP APIs, validates input, or needs meaningful unit tests.
  Prefer stdlib (`argparse`, `json`, `csv`, `datetime`, `urllib`) before adding dependencies. Keep
  a thin shell wrapper around it when command compatibility with an existing script matters.
- **Go**: for a maintained distributable binary, stronger compile-time guarantees, parallelism or
  performance work, or a tool that naturally fits into an existing Go module.
- **Cross-cutting**: use structured encoders instead of string-building; every non-trivial tool
  needs targeted tests and a README section here (usage, examples, dependencies, exact test
  command).

This standard came out of comparing three implementations of the same load-test reporting script:
[#61425](https://github.com/camunda/camunda/pull/61425) (shell), [#62289](https://github.com/camunda/camunda/pull/62289) (Python), and
[#62361](https://github.com/camunda/camunda/pull/62361) (Go). Python is the default going forward for
this class of tooling; Go remains an option once a tool becomes a maintained multi-command CLI or
binary.

Decided 2026-09-08, see the [team discussion](https://camunda.slack.com/archives/C0A22S6M4TF/p1788862132853069?thread_ts=1788811533.488189&cid=C0A22S6M4TF)
for the full reasoning. Revisit this decision if the tooling grows more complex sub-commands or
shared logic than a single script justifies.

## Profiling

Profiling moved into [`loadtestctl profile`](../../loadtestctl/README.md#profile). It copies async-profiler into the pod (current `kubectl` namespace), profiles the Java process and copies the flame graph to your local disk.

```bash
cd load-tests/loadtestctl
./loadtestctl profile <pod> [--event cpu|wall|alloc] [--duration <sec>] [--prefix <prefix>] [--output-dir <dir>] [--profiler-options <flags>]
```

The arguments of the former `executeProfiling.sh` map as follows:

- `<POD-NAME>`: the `<pod>` argument.
- `[EVENT-TYPE]`: `--event`, default `cpu`. `wall` still adds `-t`.
- `[ADDITIONAL-OPTIONS]`: `--profiler-options`, for example `--profiler-options "-t --minwidth 0.5"`.
- `-p`, `--prefix`: unchanged, default `flamegraph-`.
- `PROFILING_DURATION` and `OUTPUT_DIR`: still read, or use `--duration` (default `100`) and `--output-dir` (default `profiling`).

Example with wall clock profiling for 200 seconds:

```
$ ./loadtestctl profile camunda-0 --event wall --duration 200
...
Profiling wall of process 1 on camunda-0 for 200 seconds
...
report=profiling/flamegraph-wall.html
```

**GitHub Actions Workflow:**
You can also use the [Profile Load Test workflow](https://github.com/camunda/camunda/actions/workflows/profile-load-test.yml) to profile pods running in load tests. This workflow allows you to select the load test name, pod name, and optional profiler options (it profiles the cpu and alloc events) through the GitHub UI.

## PartitionDistribution.sh

**Usage:**

```bash
./partitionDistribution.sh {nodes} {partitionCount} {replicationFactor}
```

This script will calculate the distribution of partitions in a cluster.

_Example Output:_

```bash
$ ./partitionDistribution.sh 3 3 3
Distribution:
P\N|	N 0|	N 1|	N 2
P 0|	L  |	F  |	F
P 1|	F  |	L  |	F
P 2|	F  |	F  |	L

Partitions per Node:
N 0: 3
N 1: 3
N 2: 3
```

