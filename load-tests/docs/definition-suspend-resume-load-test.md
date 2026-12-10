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

| | Question | Target instances | Timers come due |
|---|---|---|---|
| **S1** | How long does suspending ~100k running instances take, and how much does it slow down other load? | 100k, waiting on a timer | after the cycle, so the instances complete on their own |
| **S2** | How long does resume take when the timers of the suspended instances came due during the hold, under creation load? | 100k, waiting on a timer | during the hold: their triggers buffer and are drained on resume |

Each scenario runs as parallel arms on separate clusters, started together:

- **A, baseline:** `suspend-enabled=false`. Same cycle and the same instances and timers, but
  nothing is suspended.
- **B, with instances:** `suspend-enabled=true`, `include-process-instances=true`.
- **C, definition only (S1 only, optional):** `include-process-instances=false`. Shows what
  suspending the definition costs without the batch operation.

Victim load is the `realistic` scenario in every arm. Optimize and the read benchmarks are off,
since they load secondary storage for reasons unrelated to this test.

## How the harness works

`DefinitionSuspensionMeter` runs inside the starter, gated by
`load-tester.definition-suspender.enabled`. It deploys `bpmn/definition_suspend_target.bpmn`
(start → timer catch event with due date `=timerDate` → end) and then runs a cycle:

1. **Fill:** creates `instance-count` instances at `fill-rate` per second.
2. **Wait for visibility:** waits until secondary storage shows the newest instance of every
   partition. A partition exports in order, so then all instances are there. The batch operation
   reads its items from secondary storage and misses anything not yet exported.
3. **Suspend:** at the planned time (`instance-count / fill-rate + fill-margin` after the cycle
   start), suspends the definition and waits for the batch operation to finish.
4. **Hold** for `hold-duration`, counted from the suspend command.
5. **Resume:** resumes the definition and waits for the batch operation to finish.
6. **Settle** for `settle`, then idle for `cycle-gap` before the next cycle.

The timers come due `timer-offset` after the planned suspend, spread evenly over `timer-spread`.
The due dates are fixed when the instances are created. If the suspend goes out late (logged,
and in `definition_suspender_suspend_delay`), the timers don't move with it, so keep `fill-margin`
large enough.

The client needs `SUSPEND_PROCESS_DEFINITION` and `SUSPEND_PROCESS_INSTANCE` on process
definitions, and `CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE` and `READ` on batch
operations. This branch adds them to `setup/main/values/camunda-platform-values-defaults.yaml`.

## How to run

Run S1 first: its suspend batch duration tells you how large `timer-offset` must be in S2.

### S1: suspend with ~100k running instances

Per cycle: fill for ~3.5 min, wait for visibility, plus the 2 min `fill-margin`. Then suspend,
hold 10 min, resume, settle 5 min. The timers come due 30 to 40 min after the suspend, after the
resume and while the meter is idle in its 30 min gap. So the 100k instances complete before the
next fill, at about 170 per second.

```bash
R=65622-saas-definition-suspend-resume
s1=(--set global.extraConfig.load-tester.definition-suspender.enabled=true
    --set global.extraConfig.load-tester.definition-suspender.timer-offset=30m
    --set global.extraConfig.load-tester.definition-suspender.timer-spread=10m
    --set global.extraConfig.load-tester.definition-suspender.cycle-gap=30m)
common=(-f ref=$R -f scenario=realistic -f ttl=1 -f enable-optimize=false
        -f perform-read-benchmarks=false -f stable-vms=true)
for arm in a-baseline:suspend-enabled=false b-instances:include-process-instances=true \
           c-definition:include-process-instances=false; do
  gh workflow run camunda-load-test.yml --ref $R -f name="defsusp-s1-${arm%%:*}" "${common[@]}" \
    -f load-test-load="${s1[*]} --set global.extraConfig.load-tester.definition-suspender.${arm#*:}"
done
```

### S2: resume with timers that came due while suspended

The same cycle, but the timers come due 5 to 7 min after the suspend, inside the 10 min hold.
On resume, the engine drains the buffered timer triggers of all 100k instances, while the
`realistic` load keeps creating instances. Set `timer-offset` above the suspend batch duration
measured in S1: an instance whose timer comes due before the batch suspends it simply completes
and is missing from the drain.

```bash
s2=(--set global.extraConfig.load-tester.definition-suspender.enabled=true
    --set global.extraConfig.load-tester.definition-suspender.timer-offset=5m
    --set global.extraConfig.load-tester.definition-suspender.timer-spread=2m)
for arm in a-baseline:suspend-enabled=false b-instances:include-process-instances=true; do
  gh workflow run camunda-load-test.yml --ref $R -f name="defsusp-s2-${arm%%:*}" "${common[@]}" \
    -f load-test-load="${s2[*]} --set global.extraConfig.load-tester.definition-suspender.${arm#*:}"
done
```

The runs loop until the namespace is deleted or `ttl` expires. Collect at least three cycles,
then tear down with `kubectl delete namespace c8-defsusp-s1-a-baseline` (and so on).

## What to read

Harness metrics on the starter, all tagged `op=suspend|resume` where it applies:

| Metric | Meaning |
|---|---|
| `definition_suspender_phase` | Current phase (0 idle, 1 filling, 2 waiting for visibility, 3 suspending, 4 holding, 5 resuming, 6 settling). Use it to align the other panels. |
| `definition_suspender_command_duration` | Latency of the suspend or resume command itself. |
| `definition_suspender_batch_duration` | From sending the command until the batch operation shows as finished. This includes distributing the command to all partitions and exporting the result. |
| `definition_suspender_batch_engine_duration` | Start to end date of the batch operation, as reported by the API. |
| `definition_suspender_batch_items{outcome}` | Total, completed and failed items of the last batch operation. Total should equal `instance-count`. |
| `definition_suspender_visibility_lag` | Time until secondary storage showed the last created instance. |
| `definition_suspender_suspend_delay` | How much later than planned the suspend went out. |
| `definition_suspender_*_timeouts_total`, `_fill_errors_total`, `_errors_total` | Should stay at 0. |

Cluster-side, compare arm B (and C) against A in the same phase windows:

- Victim throughput and latency of the `realistic` processes, and the gateway's
  `RESOURCE_EXHAUSTED` rate.
- `zeebe_process_definition_suspension_events_total` (suspended and resumed versions).
- Batch operation and buffered-command metrics, `zeebe_buffered_commands_events_total` in S2:
  buffered ≈ drained, dropped = 0.
- Exporter lag and secondary storage write rate during the batch operations.
