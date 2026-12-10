# Process definition suspend/resume load test

Cluster runs for [issue #65622](https://github.com/camunda/camunda/issues/65622). The engine-level
costs (the suspension check on creation, suspend/resume latency per version, the batch size limit)
are covered by the JMH benchmarks in
[PR #72921](https://github.com/camunda/camunda/pull/72921). This test covers what needs a cluster:
suspending and resuming a definition **with its running instances**
(`includeProcessInstances`, [PR #71633](https://github.com/camunda/camunda/pull/71633)). The
instances are changed by a batch operation that reads its items from secondary storage, so its
duration and its impact on other load can only be measured with exporters, secondary storage and
real traffic.

This branch is never merged. Run it from the branch (see [How to run](#how-to-run)).

## Scenarios

| | Question | Versions | Instances | Buffered timers per cycle |
|---|---|---|---|---|
| **S1** | How long does suspending and resuming ~100k running instances take, and how much does it slow down other load? | 1 | 100k | 0 |
| **S2** | The same, when some suspended instances have buffered commands to drain on resume, under creation load. | 1 | 100k | 1,000 |
| **S3** | How do suspend and resume scale with many versions? | 1k, 5k, 10k | 2 per version | 0 |

S2 uses timers for the buffered commands. A timer that comes due while its instance is suspended
fires once, and its trigger is buffered until resume. That gives an exact count per cycle. 1,000
is 1% of the instances with one buffered command each. That's a realistic amount for one definition, not
the worst case the instance suspension load tests already covered.

In S3, 10,000 versions is expected to be rejected as too large: the JMH batch size test found the
limit between 5,000 and 10,000. The run shows where it lands on a cluster, and that a rejection
changes nothing.

Each scenario runs as parallel arms on separate clusters, started together:

- **A, baseline:** `suspend-enabled=false`. Same versions, instances and timers, nothing is
  suspended. In S2 the timers then simply fire during the hold.
- **B, with instances:** `suspend-enabled=true`, `include-process-instances=true`.
- **C, definition only (S1 only, optional):** `include-process-instances=false`. Shows what
  suspending the definition costs without the batch operation.

Victim load is the `realistic` scenario in every arm. Optimize and the read benchmarks are off,
since they load secondary storage for reasons unrelated to this test. Use `stable-vms=true`:
preempted spot VMs cause failovers that reset the broker counters and add dropped requests.

## How the harness works

`DefinitionSuspensionMeter` runs inside the starter, gated by
`load-tester.definition-suspender.enabled`. At startup it deploys `version-count` versions of
`bpmn/definition_suspend_target.bpmn` (start → timer catch event with due date `=timerDate` →
end), `deploy-rate` (2) per second. Each version differs only in the process name. Then it runs
cycles:

1. **Fill:** the first cycle creates `instance-count` instances at `fill-rate` (100) per second,
   round-robin over the versions. Their timers never come due during the test, so they stay
   alive and every cycle suspends the same instances again. In S2, `buffered-timer-count` of them
   get a timer that comes due during the hold. Those complete after the resume, and each later
   cycle creates that many new ones with timers due in its own hold.
2. **Wait for visibility:** waits until secondary storage shows the newest instance of every
   partition. A partition exports in order, so then all instances are there. The batch operation
   reads its items from secondary storage and misses anything not yet exported.
3. **Quiet:** waits until `quiet-before-suspend` (15 min) after the planned end of the creation.
   Creating many instances loads the cluster on its own. This keeps that load out of the suspend
   window, as the instance suspension load tests showed was needed.
4. **Suspend:** suspends the definition by BPMN process ID, so all versions, and waits for the
   batch operation to finish.
5. **Hold** for `hold-duration` (15 min), counted from the suspend command. In S2 the timers come
   due `buffered-timer-offset` (5 min) after the planned suspend, spread over
   `buffered-timer-spread` (1 min).
6. **Resume:** resumes the definition and waits for the batch operation to finish.
7. **Settle** for `settle` (15 min), then the next cycle starts.

The buffered timers' due dates are fixed when the instances are created. If the suspend goes out
late (logged, and in `definition_suspender_suspend_delay`), the timers don't move with it.
`buffered-timer-offset` must be longer than the suspend batch duration measured in S1. Otherwise
some timers come due before the batch has suspended their instance, and those instances complete
without anything being buffered.

The client needs `SUSPEND_PROCESS_DEFINITION` and `SUSPEND_PROCESS_INSTANCE` on process
definitions, and `CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE` and `READ` on batch
operations. This branch adds them to `setup/main/values/camunda-platform-values-defaults.yaml`.

## Setup phase

Deploying and creating everything is spread out over a long setup phase, so it loads the cluster
gradually instead of in a burst. It counts as the first cycle's lead-in, before the 15 min quiet
period:

| Run | Deploy (2 per second) | Create (100 per second) |
|---|---|---|
| S1, S2: 1 version, 100k instances | - | ~17 min |
| S3: 1k versions, 2k instances | ~8 min | ~20 s |
| S3: 5k versions, 10k instances | ~42 min | ~2 min |
| S3: 10k versions, 20k instances | ~83 min | ~3.5 min |

Leave the cluster alone until `definition_suspender_phase` shows the first suspend (4). Don't
compare the setup phase against the baseline: both arms go through it the same way.

## How to run

Run S1 first: its suspend batch duration tells you whether the 5 min `buffered-timer-offset` of S2
is long enough. One cycle takes about 50 min after the first fill (15 min quiet, 15 min hold,
15 min settle, plus the batch durations). Collect at least three cycles.

```bash
R=65622-saas-definition-suspend-resume
P=global.extraConfig.load-tester.definition-suspender
common=(-f ref=$R -f scenario=realistic -f ttl=1 -f enable-optimize=false
        -f perform-read-benchmarks=false -f stable-vms=true)
run() { # run <name> <extra --set flags>
  gh workflow run camunda-load-test.yml --ref $R -f name="$1" "${common[@]}" \
    -f load-test-load="--set $P.enabled=true $2"
}
```

### S1: suspend and resume ~100k running instances

```bash
run defsusp-s1-a "--set $P.suspend-enabled=false"
run defsusp-s1-b "--set $P.include-process-instances=true"
run defsusp-s1-c "--set $P.include-process-instances=false"
```

### S2: resume with buffered timer triggers

```bash
s2="--set $P.buffered-timer-count=1000"
run defsusp-s2-a "$s2 --set $P.suspend-enabled=false"
run defsusp-s2-b "$s2 --set $P.include-process-instances=true"
```

### S3: many versions

2 instances per version. See the setup phase above for how long deploying takes.

```bash
for v in 1000 5000 10000; do
  s3="--set $P.version-count=$v --set $P.instance-count=$((v * 2))"
  run "defsusp-s3-$v-a" "$s3 --set $P.suspend-enabled=false"
  run "defsusp-s3-$v-b" "$s3 --set $P.include-process-instances=true"
done
```

The runs loop until the namespace is deleted or `ttl` expires. Tear down with
`kubectl delete namespace c8-defsusp-s1-a` (and so on).

## What to read

Harness metrics on the starter, tagged `op=suspend|resume` where it applies:

| Metric | Meaning |
|---|---|
| `definition_suspender_phase` | Current phase (0 idle, 1 deploying, 2 filling, 3 waiting before suspend, 4 suspending, 5 holding, 6 resuming, 7 settling). Use it to align the other panels. |
| `definition_suspender_command_duration` | Latency of the suspend or resume command itself. |
| `definition_suspender_changed_versions` | Versions the last command changed. Equals `version-count`. |
| `definition_suspender_batch_duration` | From sending the command until the batch operation shows as finished. This includes distributing the command to all partitions and exporting the result. |
| `definition_suspender_batch_engine_duration` | Start to end date of the batch operation, as reported by the API. |
| `definition_suspender_batch_items{outcome}` | Total, completed and failed items of the last batch operation. Total equals the live instances. |
| `definition_suspender_visibility_lag` | Time until secondary storage showed the last created instance. |
| `definition_suspender_suspend_delay` | How much later than planned the suspend went out. |
| `definition_suspender_errors_total` | Rejected or failed commands. Expected for 10k versions in S3, 0 otherwise. |
| `definition_suspender_*_timeouts_total`, `_fill_errors_total` | Should stay at 0. |

Cluster-side, compare arm B (and C) against A in the same phase windows:

- Victim throughput and latency of the `realistic` processes, and the gateway's
  `RESOURCE_EXHAUSTED` rate.
- `zeebe_process_definition_suspension_events_total` (suspended and resumed versions).
- Batch operation metrics, and in S2 `zeebe_buffered_commands_events_total`: buffered ≈ drained
  ≈ `buffered-timer-count` per cycle, dropped = 0.
- Exporter lag and secondary storage write rate during the batch operations.
