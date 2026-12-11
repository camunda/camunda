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
| **H** | Does the batch operation complete normally for heavy instances, with many buffered commands to drain on resume? | Own heavy process | 100, each with 5 jobs, 5 message subscriptions, 5 user tasks and 2 timers | 15 min wait, suspend, 15 min hold, resume, 15 min settle, cancel and create anew |
| **V** | How do suspend and resume scale with many versions? | Own simple process | 2 per version: 1k, 5k and 10k versions | 15 min wait, suspend, 15 min hold, resume, 15 min settle |
| **S** | How long does handing the start events over to the previous version and back take on a cluster, and is no start lost or doubled? | Own process with a message, signal, timer and conditional start event, 2 versions | None kept running: 10 messages, signals and conditions per second start short instances | 15 min wait, suspend the latest version, 15 min hold, resume it, 15 min settle |

R and H repeat the process instance runs of 2026-09-17: the realistic batch run (about 15
instances per batch, 5 min apart) and the heavy run with 100 instances. H gives every instance's
timers a due date inside the hold, so all 200 timer triggers per cycle are buffered and drained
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

Every scenario also runs a deployment probe (`deploy-probe-interval`, 30 s). Definition suspend
and resume are distributed to the other partitions in the same queue as deployments, so a
deployment sent while a suspend or resume still waits for every partition to acknowledge reaches
them only after it. The deploy command answers before that distribution, so the probe deploys a
new version of a small process, then keeps creating instances of it until every partition has
started one. A partition the deployment hasn't reached yet rejects the creation. The time until
then is tagged with the meter's phase when the deployment was sent; arm A gives the baseline.

The buffered timers' due dates are fixed when the instances are created. If the suspend goes out
late (logged, and in `definition_suspender_suspend_delay`), the timers don't move with it.
`buffered-timer-offset` must be longer than the suspend batch duration. Otherwise some timers come
due before the batch has suspended their instance, and those instances complete without anything
being buffered.

The client needs `SUSPEND_PROCESS_DEFINITION`, `SUSPEND_PROCESS_INSTANCE` and
`CANCEL_PROCESS_INSTANCE` on process definitions, and
`CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE` (which also covers resume) and `READ` on batch
operations. They are granted through the form, see [How to run](#how-to-run).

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

Start every arm from
[Camunda load test](https://github.com/camunda/camunda/actions/workflows/camunda-load-test.yml)
→ **Run workflow**, all arms of a scenario at the same time. Nothing in this branch changes the
cluster setup by default: the meter is off unless `load-test-load` enables it, and the permissions
come from `platform-helm-values`.

| Form field | Value |
|---|---|
| Use workflow from | `main` |
| name | `defsusp-<scenario>-<arm>`, e.g. `defsusp-r-c` or `defsusp-v-5000-a` |
| ref | `65622-saas-definition-suspend-resume` |
| scenario | `realistic` |
| secondary-storage-type | `elasticsearch` (default) |
| load-test-load | the scenario's line, a space, then the arm's line (below) |
| platform-helm-values | the permissions line (below) |
| stable-vms | on |
| enable-optimize | off |
| perform-read-benchmarks | off |
| ttl | `1` (default): even V 10k, with its ~1.5 h setup, fits three cycles |

All other fields keep their defaults. One cycle takes about 10 min in R, and about 50 min in H, V
and S. Collect at least three cycles. Tear a run down with
`kubectl delete namespace c8-defsusp-r-a` (and so on), or let `ttl` expire.

### platform-helm-values: permissions (every run)

Adds two authorizations for the load-test client after the five the default values grant (indexes
0 to 4), so those stay as they are:

```text
--set orchestration.security.initialization.authorizations[5].ownerType=CLIENT --set orchestration.security.initialization.authorizations[5].ownerId=orchestration --set orchestration.security.initialization.authorizations[5].resourceType=PROCESS_DEFINITION --set orchestration.security.initialization.authorizations[5].resourceId=* --set orchestration.security.initialization.authorizations[5].permissions[0]=SUSPEND_PROCESS_DEFINITION --set orchestration.security.initialization.authorizations[5].permissions[1]=SUSPEND_PROCESS_INSTANCE --set orchestration.security.initialization.authorizations[5].permissions[2]=CANCEL_PROCESS_INSTANCE --set orchestration.security.initialization.authorizations[6].ownerType=CLIENT --set orchestration.security.initialization.authorizations[6].ownerId=orchestration --set orchestration.security.initialization.authorizations[6].resourceType=BATCH --set orchestration.security.initialization.authorizations[6].resourceId=* --set orchestration.security.initialization.authorizations[6].permissions[0]=CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE --set orchestration.security.initialization.authorizations[6].permissions[1]=READ
```

### load-test-load: arms

| Arm | Append |
|---|---|
| A, baseline | `--set global.extraConfig.load-tester.definition-suspender.suspend-enabled=false` |
| B, instances by batch operation | `--set global.extraConfig.load-tester.definition-suspender.suspend-enabled=true --set global.extraConfig.load-tester.definition-suspender.suspend-mode=INSTANCES` |
| C, definition with instances | `--set global.extraConfig.load-tester.definition-suspender.suspend-enabled=true --set global.extraConfig.load-tester.definition-suspender.suspend-mode=DEFINITION --set global.extraConfig.load-tester.definition-suspender.include-process-instances=true` |
| C, latest version only (S) | `--set global.extraConfig.load-tester.definition-suspender.suspend-enabled=true --set global.extraConfig.load-tester.definition-suspender.suspend-mode=DEFINITION --set global.extraConfig.load-tester.definition-suspender.include-process-instances=true --set global.extraConfig.load-tester.definition-suspender.latest-version-only=true` |

### R: realistic load (arms A, B, C)

`settle=0s`: the next cycle's 5 min wait is the gap after the resume.

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.target=STARTER --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=5m --set global.extraConfig.load-tester.definition-suspender.hold-duration=5m --set global.extraConfig.load-tester.definition-suspender.settle=0s --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

### H: heavy instances (arms A, B, C)

In arm A the timers fire during the hold instead of being buffered. Check the suspend batch
duration in B and C against the 5 min `buffered-timer-offset`.

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.bpmn-path=bpmn/definition_suspend_heavy_target.bpmn --set global.extraConfig.load-tester.definition-suspender.process-id=definitionSuspendHeavyTarget --set global.extraConfig.load-tester.definition-suspender.instance-count=100 --set global.extraConfig.load-tester.definition-suspender.fill-rate=1 --set global.extraConfig.load-tester.definition-suspender.job-count=5 --set global.extraConfig.load-tester.definition-suspender.subscription-count=5 --set global.extraConfig.load-tester.definition-suspender.user-task-count=5 --set global.extraConfig.load-tester.definition-suspender.timer-count=2 --set global.extraConfig.load-tester.definition-suspender.buffered-timer-count=100 --set global.extraConfig.load-tester.definition-suspender.buffered-timer-offset=5m --set global.extraConfig.load-tester.definition-suspender.buffered-timer-spread=1m --set global.extraConfig.load-tester.definition-suspender.recreate-each-cycle=true --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=15m --set global.extraConfig.load-tester.definition-suspender.hold-duration=15m --set global.extraConfig.load-tester.definition-suspender.settle=15m --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

### V: many versions (1k and 5k: arms A, C; 10k: arm C)

2 instances per version. See the setup phase above for how long deploying takes.

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.version-count=1000 --set global.extraConfig.load-tester.definition-suspender.instance-count=2000 --set global.extraConfig.load-tester.definition-suspender.deploy-rate=2 --set global.extraConfig.load-tester.definition-suspender.fill-rate=100 --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=15m --set global.extraConfig.load-tester.definition-suspender.hold-duration=15m --set global.extraConfig.load-tester.definition-suspender.settle=15m --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.version-count=5000 --set global.extraConfig.load-tester.definition-suspender.instance-count=10000 --set global.extraConfig.load-tester.definition-suspender.deploy-rate=2 --set global.extraConfig.load-tester.definition-suspender.fill-rate=100 --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=15m --set global.extraConfig.load-tester.definition-suspender.hold-duration=15m --set global.extraConfig.load-tester.definition-suspender.settle=15m --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.version-count=10000 --set global.extraConfig.load-tester.definition-suspender.instance-count=20000 --set global.extraConfig.load-tester.definition-suspender.deploy-rate=2 --set global.extraConfig.load-tester.definition-suspender.fill-rate=100 --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=15m --set global.extraConfig.load-tester.definition-suspender.hold-duration=15m --set global.extraConfig.load-tester.definition-suspender.settle=15m --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

### S: start event handover (arms A, C latest version only)

```text
--set global.extraConfig.load-tester.definition-suspender.enabled=true --set global.extraConfig.load-tester.definition-suspender.bpmn-path=bpmn/definition_suspend_start_events.bpmn --set global.extraConfig.load-tester.definition-suspender.process-id=definitionSuspendStartEvents --set global.extraConfig.load-tester.definition-suspender.version-count=2 --set global.extraConfig.load-tester.definition-suspender.instance-count=0 --set global.extraConfig.load-tester.definition-suspender.start-event-rate=10 --set global.extraConfig.load-tester.definition-suspender.start-message-ttl=1m --set global.extraConfig.load-tester.definition-suspender.quiet-before-suspend=15m --set global.extraConfig.load-tester.definition-suspender.hold-duration=15m --set global.extraConfig.load-tester.definition-suspender.settle=15m --set global.extraConfig.load-tester.definition-suspender.deploy-probe-interval=30s
```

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
| `definition_suspender_deploy_probe_usable_duration{phase}` | Time from sending a probe deployment until every partition started an instance of it, by the phase it was sent in. Compare suspending, holding and resuming against the same phases in arm A. |
| `definition_suspender_deploy_probe_command_duration{phase}` | Latency of the deploy command itself, which answers before the distribution. |
| `definition_suspender_deploy_probe_rejections_total`, `_timeouts_total`, `_errors_total` | Creations rejected because the deployment hadn't reached the partition yet (expected, more while blocked), and deployments not usable within `deploy-probe-timeout` (5 min) or failed (should stay at 0). |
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
- Pending and in-flight command distributions of the `DEPLOYMENT` queue, next to the deployment
  probe.
- Batch operation metrics, and in H `zeebe_buffered_commands_events_total`: buffered ≈ drained
  ≈ 200 per cycle (100 instances × 2 timers), dropped = 0.
- Exporter lag and secondary storage write rate during the batch operations.
