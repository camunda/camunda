---
name: load-test-gcp-logs
description: >-
    Fetch logs from Google Cloud Logging for a namespace in the camunda-benchmark cluster:
    Kubernetes container logs, Kubernetes events (OOMKilled, BackOff, Evicted), Kubernetes audit
    logs (who created, changed or deleted a resource) and node preemption events.
    Use when the namespace is gone, to find out why or by whom a namespace or resource was deleted,
    changed or is missing, to read old logs of pods that are gone or were rescheduled, to read
    GCP/GKE audit logs, or to correlate logs with precise timestamps.
---

# Fetch logs from Google Cloud Logging

Read logs from the `camunda-benchmark` GKE cluster with `scripts/gcp-logs.py` (in this skill's
folder). The script fixes the cluster and GCP project name: do not ask for it or change it.

It requires Python 3.11 or newer and [`gcloud`](https://cloud.google.com/cli).

## When to use

* The namespace is gone, so `kubectl` cannot read its pods or logs.
* You need to know who or what deleted, changed or created a namespace or resource, or why it is
  missing.
* The pods are gone or were rescheduled, and you need their old logs.
* You need the GCP/GKE audit logs.
* You need to correlate logs with precise timestamps.

Never answer "I cannot tell" or "the cause is unknown" because a namespace or resource is gone. The
logs stay in GCP after the deletion: run `audit` (and `events`) before you answer.

To start, stop or inspect a load test, or to read the current logs of a running pod, use the
`load-test-ops` skill.

## Which query first

* A pod restarted, was killed or did not start: `events --triage`, then `container` for the logs
  before the restart.
* An application error or anomaly: `container`.
* Who created, changed or deleted a resource, or why it is missing: `audit` (see
  [references/audit.md](references/audit.md)).
* A node may have been preempted: `preempt` (see
  [references/preemption.md](references/preemption.md)).

## Usage

```bash
scripts/gcp-logs.py <container|events|audit|preempt> <namespace> [options]
```

`namespace` is required, for example `c8-test`. Options:

* `--start <time>` and `--end <time>`: local time, for example `"2026-12-11 14:25"`. Default: `--end` is
  now and `--start` is 6 hours before `--end`.
* `--pod <name>`: a pod (`container`, `events`). Repeat it to query several pods at once.
* `--container <name>`: a container (`container`). Repeatable.
* `--severity <level>`: minimum severity (`container`, default `ERROR`, `ALL` removes the filter).
* `--match <text>`: free-text match on the message (`container`).
* `--triage`: only `OOMKilling`, `BackOff`, `Evicted`, `FailedScheduling` and `Killing` (`events`).
* `--limit <n>` and `--order <asc|desc>`: defaults are 10000 (`container`) or 1000 (others) and
  `desc`.
* `--output <file>`: write the logs to a file and print its path and line count. Required for
  `container`. Use a different file for each query you want to keep. `-` prints the logs to stdout.
* `--links`: add a Logs Explorer link to each entry as the last field.

For a past incident, set `--start` and `--end` to the incident time ±5 minutes. A query without a
lower bound and with `--order asc` can take minutes. Report times in the local timezone, never UTC.

Keep the report to the cause and its evidence. Once the logs show the cause, state it once. Do not list
the causes that were ruled out (no `OOMKilled`, no `Evicted`) or repeat the same finding in several
sections.

If a query fails, do not run a separate check first:

* Authentication error: ask the user to run `! gcloud auth login`, then retry.
* Other error that is not a filter syntax error (for example `PERMISSION_DENIED`): do not retry.
  Show the error and ask the user to request access from the team that owns the cluster, or to run
  `gcloud config set account <account>`.

## Links to Logs Explorer

Every run ends with an `explorer:` line: a Logs Explorer link to the same query over the queried
time range. When you report logs to the user, always give a link, so that one click shows the actual
logs:

* For a specific event, run the query again with `--links`, a narrow time window and `--match` or
  `--limit` to keep the output small, and use the link at the end of that entry.
* For a series of events, use the `explorer:` link of a query whose `--start` and `--end` cover
  exactly that range.

Do not truncate lines that contain a link (`cut -c`, `head -c`): a cut link does not open. Never
write or edit a Logs Explorer link by hand. Write each link as a Markdown link with the text "🔗 Log
Explorer", after the finding it supports, for example
`camunda-0 was OOMKilled at 08:19 ([🔗 Log Explorer](<link>))`.

## Container logs

The script writes the entries to `--output` and prints the path, the line count and the 20 most
frequent messages (numbers replaced by `N`). Do not print the whole file. To read around a message,
use `grep -n -m1 "<text>" <file>` and `sed -n '<from>,<to>p' <file>`.

Each line holds tab-separated time, pod, container, severity, structured message
(`jsonPayload.message`) and plain message (`textPayload`). One of the two messages is empty.

Start with `ERROR` severity and a tight time window, then widen. Use `--severity WARNING` when no
error line explains the failure.

### Logs before a restart

Cloud Logging keeps the previous container instance under the same pod and container labels:

1. Get the time the previous instance stopped:

   ```bash
   kubectl get pod <pod> -n "$NAMESPACE" \
     -o jsonpath='{.status.containerStatuses[*].lastState.terminated.finishedAt}'
   ```

2. Run `container` with `--pod`, `--container`, `--severity ALL`, `--end` set to that time and
   `--order desc`.

## Kubernetes events

Events give the reason a pod stopped or did not start (`OOMKilled`, `BackOff`, `Evicted`,
`FailedScheduling`, `Killing`) and the node it was scheduled on (reason `Scheduled`).

```bash
scripts/gcp-logs.py events "$NAMESPACE" --triage --start "2026-12-11 14:25" --end "2026-12-11 14:35"
```

Remove `--triage` to see all events. With `--triage`, `OOMKilling` events of all namespaces are included because GKE reports them against the node: match them to the pod by time and node.
