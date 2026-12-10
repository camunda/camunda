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

The scenarios follow the process instance suspend/resume load tests
([#prj-pdp-3526-suspend--resume-process-instance](https://camunda.slack.com/archives/C0AJXAUUY65)),
so both features can be compared on the same setup: suspending the instances by themselves with a
batch operation, against suspending the definition with its instances.

This branch is never merged. Run it from the branch (see [How to run](#how-to-run)).

## Scenarios

| | Question | Target | Instances | Cycle |
|---|---|---|---|---|
| **R** | On realistic load, how does suspending the definition with its instances compare to suspending the instances by a batch operation? | `bankDisputeHandling` of the `realistic` scenario | Whatever the starter has running, about 15 | 5 min wait, suspend, 5 min hold, resume |
| **H** | Does the batch operation complete normally for heavy instances, with many buffered commands to drain on resume? | Own heavy process | 100, each with 4 jobs, 4 message subscriptions and 200 timers | 15 min wait, suspend, 15 min hold, resume, 15 min settle, cancel and create anew |
| **V** | How do suspend and resume scale with many versions? | Own simple process | 2 per version: 1k, 5k and 10k versions | 15 min wait, suspend, 15 min hold, resume, 15 min settle |
| **S** | How long does handing the start events over to the previous version and back take on a cluster, and is no start lost or doubled? | Own process with a message, signal, timer and conditional start event, 2 versions | None kept running: 10 messages, signals and conditions per second start short instances | 15 min wait, suspend the latest version, 15 min hold, resume it, 15 min settle |

R and H repeat the process instance runs of 2026-09-17: the realistic batch run (about 15
instances per batch, 5 min apart) and the heavy run with 100 instances. H gives every instance's
timers a due date inside the hold, so all 20,000 timer triggers per cycle are buffered and drained
on resume. Its 15 min spacing between creating, suspending and resuming keeps the creation load out
of the measured windows: in the instance runs, creating heavy instances caused backpressure.

S suspends only the latest version, so its start events move to the previous version and back
with resume. Only the latest active version of a process holds its start events. Moving them means
closing and opening the subscriptions on every partition, and recreating the timer start event on
the deployment partition. The JMH benchmarks measure the engine's share of that for many start
events; S measures how long it takes until every partition starts instances of the new holder,
with the command distributed over the network.

In V, 10,000 versions is expected to be rejected as too large: the JMH batch size test found the
limit between 5,000 and 10,000. The run shows where it lands on a cluster, and that a rejection
changes nothing.

Each scenario runs as parallel arms on separate clusters, started together. The arms differ in one
setting only:

- **A, baseline:** `suspend-enabled=false`. The same cycle, nothing is suspended.
- **B, instances by batch operation:** `suspend-mode=INSTANCES`. A process instance suspend batch
  operation over the target's active instances, and a resume batch operation over its suspended
  ones. The definition stays active. This is what the process instance runs did.
- **C, definition with instances:** `suspend-mode=DEFINITION`, `include-process-instances=true`.

V and S run A and C only, since they are about the definition's versions and start events. V's
10k run is C only. S runs C with `latest-version-only=true`.

Victim load is the `realistic` scenario in every arm. Optimize and the read benchmarks are off,
since they load secondary storage for reasons unrelated to this test. Use `stable-vms=true`:
preempted spot VMs cause failovers that reset the broker counters and add dropped requests.

In R, the starter keeps creating `bankDisputeHandling` instances during the hold. In arm C those
creations are rejected, because the definition is suspended: about 300 per 5 min hold at the
`realistic` rate. Arm B keeps creating them. Read the starter's creation errors separately from the
victim latency, and don't count them as a failure.

## How the harness works

`DefinitionSuspensionMeter` runs inside the starter, gated by
`load-tester.definition-suspender.enabled`. With `target=STARTER` (R) it suspends the starter's own
process and instances, and creates nothing itself. With `target=OWN` (H, V) it deploys
`version-count` versions of `bpmn-path`, `deploy-rate` (2) per second. Each version differs only in
the process name. Then it runs cycles:

1. **Fill** (own target only): creates `instance-count` instances at `fill-rate` (100) per second,
   round-robin over the versions. Their timers never come due, so they stay alive and every cycle
   suspends the same instances again. With `recreate-each-cycle`, each cycle creates them anew.
   The first `buffered-timer-count` instances get timers that come due during the hold instead.
2. **Wait for visibility:** waits until secondary storage shows the newest instance of every
   partition. A partition exports in order, so then all instances are there. The batch operation
   reads its items from secondary storage and misses anything not yet exported.
3. **Wait:** waits until `quiet-before-suspend` (15 min) after the planned end of the creation.
   Creating many instances loads the cluster on its own. This keeps that load out of the suspend
   window.
4. **Suspend** by BPMN process ID, so all versions, and wait for the batch operation to finish.
5. **Hold** for `hold-duration` (15 min), counted from the suspend command. Buffered timers come
   due `buffered-timer-offset` (5 min) after the planned suspend, spread over
   `buffered-timer-spread` (1 min).
6. **Resume** and wait for the batch operation to finish.
7. **Settle** for `settle` (15 min).
8. **Cancel** (with `recreate-each-cycle`): cancels the instances it created, at the fill rate.
   Then the next cycle starts.

`bpmn/definition_suspend_target.bpmn` (V) is start → timer catch event with due date `=timerDate`
→ end. `bpmn/definition_suspend_heavy_target.bpmn` (H) forks into parallel multi-instance
branches: `job-count` service tasks, `subscription-count` receive tasks, `user-task-count` user
tasks and `timer-count` timers, all with due date `=timerDate`. Nothing works on the jobs or
correlates the messages, so the instances stay alive until canceled.

For S, `bpmn/definition_suspend_start_events.bpmn` has four start events, each followed by a
service task of its own job type. A probe in the starter publishes messages (with a TTL, so one
published while no partition holds the subscription is kept), broadcasts signals and evaluates
conditions, each at `start-event-rate` per second; the timer start event fires every 10 s. A
worker completes the jobs and records which version started each instance. Before a suspend or
resume, the harness notes which version should hold the start events afterwards; the first
instance that version starts on a partition gives the handover duration on that partition.

The buffered timers' due dates are fixed when the instances are created. If the suspend goes out
late (logged, and in `definition_suspender_suspend_delay`), the timers don't move with it.
`buffered-timer-offset` must be longer than the suspend batch duration. Otherwise some timers come
due before the batch has suspended their instance, and those instances complete without anything
being buffered.

The client needs `SUSPEND_PROCESS_DEFINITION`, `SUSPEND_PROCESS_INSTANCE` and
`CANCEL_PROCESS_INSTANCE` on process definitions, and
`CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE` and `READ` on batch operations. This branch adds
them to `setup/main/values/camunda-platform-values-defaults.yaml`.

## Setup phase

Deploying and creating everything is spread out over a long setup phase, so it loads the cluster
gradually instead of in a burst. It counts as the first cycle's lead-in, before the 15 min wait:

| Run | Deploy (2 per second) | Create |
|---|---|---|
| R | - | - |
| H: 100 heavy instances at 1 per second, every cycle | - | ~2 min |
| V: 1k versions, 2k instances at 100 per second | ~8 min | ~20 s |
| V: 5k versions, 10k instances | ~42 min | ~2 min |
| V: 10k versions, 20k instances | ~83 min | ~3.5 min |
| S: 2 versions | 1 s | - |

Leave the cluster alone until `definition_suspender_phase` shows the first suspend (4). Don't
compare the setup phase against the baseline: all arms go through it the same way.

## How to run

One cycle takes about 10 min in R, and about 50 min in H and V. Collect at least three cycles.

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

### R: realistic load

`settle=0s`: the next cycle's 5 min wait is the gap after the resume.

```bash
r="--set $P.target=STARTER --set $P.quiet-before-suspend=5m --set $P.hold-duration=5m"
r+=" --set $P.settle=0s"
run defsusp-r-a "$r --set $P.suspend-enabled=false"
run defsusp-r-b "$r --set $P.suspend-mode=INSTANCES"
run defsusp-r-c "$r --set $P.suspend-mode=DEFINITION"
```

### H: heavy instances

In arm A the timers fire during the hold instead of being buffered. Check the suspend batch
duration in B and C against the 5 min `buffered-timer-offset`.

```bash
h="--set $P.bpmn-path=bpmn/definition_suspend_heavy_target.bpmn"
h+=" --set $P.process-id=definitionSuspendHeavyTarget --set $P.recreate-each-cycle=true"
h+=" --set $P.instance-count=100 --set $P.fill-rate=1 --set $P.buffered-timer-count=100"
h+=" --set $P.job-count=4 --set $P.subscription-count=4 --set $P.timer-count=200"
run defsusp-h-a "$h --set $P.suspend-enabled=false"
run defsusp-h-b "$h --set $P.suspend-mode=INSTANCES"
run defsusp-h-c "$h --set $P.suspend-mode=DEFINITION"
```

### V: many versions

2 instances per version. See the setup phase above for how long deploying takes.

```bash
for v in 1000 5000 10000; do
  vs="--set $P.version-count=$v --set $P.instance-count=$((v * 2))"
  if [ "$v" -lt 10000 ]; then run "defsusp-v-$v-a" "$vs --set $P.suspend-enabled=false"; fi
  run "defsusp-v-$v-c" "$vs --set $P.suspend-mode=DEFINITION"
done
```

### S: start event handover

```bash
s="--set $P.bpmn-path=bpmn/definition_suspend_start_events.bpmn"
s+=" --set $P.process-id=definitionSuspendStartEvents --set $P.version-count=2"
s+=" --set $P.instance-count=0 --set $P.start-event-rate=10"
run defsusp-s-a "$s --set $P.suspend-enabled=false"
run defsusp-s-c "$s --set $P.suspend-mode=DEFINITION --set $P.latest-version-only=true"
```

The runs loop until the namespace is deleted or `ttl` expires. Tear down with
`kubectl delete namespace c8-defsusp-r-a` (and so on).

## What to read

Harness metrics on the starter, tagged `op=suspend|resume` where it applies:

| Metric | Meaning |
|---|---|
| `definition_suspender_phase` | Current phase (0 idle, 1 deploying, 2 filling, 3 waiting before suspend, 4 suspending, 5 holding, 6 resuming, 7 settling, 8 canceling). Use it to align the other panels. |
| `definition_suspender_command_duration` | Latency of the suspend or resume command itself. |
| `definition_suspender_changed_versions` | Versions the last command changed (arm C only). Equals `version-count`. |
| `definition_suspender_batch_duration` | From sending the command until the batch operation shows as finished. In arm C this includes distributing the command to all partitions. In R, compare with the end-to-end times of the instance run (1.34 s suspend, 1.08 s resume). |
| `definition_suspender_batch_engine_duration` | Start to end date of the batch operation, as reported by the API. In R, compare with the engine times of the instance run (0.25 s suspend, 0.20 s resume). |
| `definition_suspender_batch_items{outcome}` | Total, completed and failed items of the last batch operation. Total equals the live instances. Failed should stay at 0. |
| `definition_suspender_visibility_lag` | Time until secondary storage showed the last created instance. |
| `definition_suspender_suspend_delay` | How much later than planned the suspend went out. |
| `definition_suspender_errors_total` | Rejected or failed commands. Expected for 10k versions in V, 0 otherwise. |
| `definition_suspender_*_timeouts_total`, `_fill_errors_total` | Should stay at 0. |
| `definition_suspender_handover_duration{op,type}` | S: per partition, time from the suspend or resume command until the version that should now hold the start events starts an instance. Includes the job activation and, for the timer, up to its 10 s cycle. The maximum over partitions is the full handover. |
| `definition_suspender_start_events_total{type,version}` | S: instances started per start event type and version (v1, v2). Shows when the starts move to v1 and back. |
| `definition_suspender_start_triggers_total{type}`, `_start_trigger_errors_total` | S: messages, signals and conditions sent, and those that failed. Started ≈ sent for messages; signals and conditions sent during a handover gap may start nothing. |
| `definition_suspender_start_misses_total{type=conditional}` | S: evaluated conditions that started no instance. |
| `definition_suspender_start_duplicates_total{type=message}` | S: messages that started more than one instance. Should stay at 0. |
| `definition_suspender_start_latency{type}`, `_timer_start_interval` | S: time from sending to the job, and time between timer starts around a handover. |

Cluster-side, compare arms B and C against A in the same phase windows:

- Victim throughput and latency of the `realistic` processes, and the gateway's
  `RESOURCE_EXHAUSTED` rate.
- `zeebe_process_definition_suspension_events_total` (suspended and resumed versions, arm C).
- In S, message subscription and timer metrics around the handover.
- Batch operation metrics, and in H `zeebe_buffered_commands_events_total`: buffered ≈ drained
  ≈ 20,000 per cycle (100 instances × 200 timers), dropped = 0.
- Exporter lag and secondary storage write rate during the batch operations.
