# Stop tenant processing when its CPU budget is exhausted

**Status**: Proposed (8.11)

**Purpose**: Enforce the physical tenant CPU budget from [ADR 0016](0016-811-physical-tenant-actor-pool-and-cpu-accounting.md)
without stopping Raft or starving partition control work.

## Decision

For [#71024](https://github.com/camunda/camunda/issues/71024), pause actors at dispatch in the
existing tenant actor pool, rather than moving control actors to the broker scheduler. This keeps
tenant attribution and adds no threads.

An actor is paused by default while its pool's budget is exhausted. A pause ends when the debt is
repaid, so it lasts at most the maximum repay time (1 s) plus one sample period if nothing else is
charged. Most actors tolerate that delay. An actor opts out by overriding
`Actor#pausesWhenCpuBudgetExhausted` only if:

1. a thread outside the budget waits synchronously on it, so pausing it would stall that thread;
2. it reports health that must stay current while the budget is exhausted; or
3. it enforces the budget itself.

Each opted-out actor is still charged while it runs and so extends the pause of all others, which
is why the list is kept as short as possible:

- The snapshot store, by rule 1: Raft's follower thread blocks on it while it receives a snapshot
  (creating the received snapshot, applying each chunk, persisting it). Raft itself runs on
  separate threads and never goes through actor dispatch. When the tenant pools are on, the broker
  creates those Raft threads in the tenant's thread group, so their CPU is charged to the tenant
  but the gate never pauses them.
- The partition actor, by rule 2: it passes component health reports on to the broker and handles
  Raft role changes. Debt is only bounded if the opted-out actors use less than the quota; a flood
  of rejected commands can keep a tenant exhausted for longer. The stream processor then reports
  itself as blocked, and the broker must see that report instead of a stale healthy one.
- The command API request handler and command API service, by rule 3: the handler rejects new
  commands while the budget is exhausted, and the service feeds it leadership and disk-space state
  so rejections report the right error (for example, `PARTITION_LEADER_MISMATCH` immediately after
  step-down instead of `RESOURCE_EXHAUSTED`). The service handles no per-request work.

The query and admin API handlers are paused like any other actor; they see at most the delay above.

Each `ActorScheduler` owns one `CpuBudgetGate`, shared by its CPU and I/O thread groups:

- While the gate is exhausted, a worker that dequeues a paused actor sets its task aside instead of
  running it. The task keeps its `QUEUED` state, so new jobs for the actor do not submit it again.
  Each actor is set aside at most once per exhaustion, because a queue holds actors, not jobs. The
  queues soon hold only actors that keep running, so we need no second set of queues. A worker
  that finds no work uses the normal idle strategy, and submissions from other threads wake it as
  usual.
- On refill, the gate resubmits the set-aside tasks through the normal submission path and wakes
  every worker of their thread groups, so that workers that receive no task can steal one.
- Setting a task aside and refilling take the same lock, so no task is set aside after a refill.
  Resubmission runs outside the lock.
- Stopping the scheduler retires the gate: it opens for good, so the scheduler can drain its
  actors, and late samples cannot close it again.

With `cpu-allocation.mode: none` there is no sampler, so the gate stays open. The cost per dispatch
is then one volatile read.

The CPU sampler closes a registration's gate when the group has positive debt and opens it when
the debt is repaid. It refills on the sampler thread, which belongs to no tenant group, so tenants
are not charged for resubmission. Removing a registration, or closing the sampler, opens its gate.
A new pool has a new scheduler and gate, so samples of a released pool cannot affect its
replacement. The root-only `camunda.system.cpu-allocation.sample-period` defaults to 100 ms. It
controls how often we check the debt; every sample's budget is still actual elapsed time times the
quota.

On the leader, the command API rejects new commands with `RESOURCE_EXHAUSTED` before consulting
the log writer. This is tenant-local and independent of the partition request limiter. The
limiter still rejects when its own partition has too many unprocessed commands in flight.

For [#71025](https://github.com/camunda/camunda/issues/71025), exporters obtain dedicated
background executors from `Context.createScheduledExecutor`. The broker binds workers to the
tenant's thread group and the same `CpuBudgetGate`; workers wait for the gate before running each
task, independently of the exporter director's IO workers. The exporter owns the executor
lifecycle. Standalone contexts and the shared scheduler return ordinary executors, and the gate
stays open without CPU accounting. Because a platform thread's group cannot be changed after
construction, the broker recreates out-of-group workers in the tenant group, preserving thread
settings but not custom thread subclasses or wrapped runnables. Exporters must not synchronously
wait for background work from exporter callbacks.

See [Monitor CPU capacity on a Zeebe broker](../broker-cpu-capacity.md) for the broker gauges and an overcommit alert rule.

## Alternatives

- **Separate control and processing queues per worker.** Workers poll the control queues first
  and skip the processing queues while exhausted. This needs a second wait-and-signal mechanism
  next to the idle strategy, because both queue sets stay full during exhaustion. It also costs an
  extra steal sweep on every dispatch, even when the budget is not exhausted.
- **Move control actors to the broker scheduler.** No dispatch changes, but their CPU would no
  longer be charged to the tenant.

## Consequences

- Enforcement is sampled and non-preemptive. An actor that is running when the budget is
  exhausted finishes its current execution. CPU spent between reads and on work already
  dispatched can exceed a sample's budget. Later samples repay the debt; unused budget does not
  accumulate. A tenant can stay idle for a whole sample even if it needs only part of that budget
  to repay its debt. The performance test measures the overshoot per sample and the sustained
  CPU ratio of continuously backlogged pools whose sizes are proportional to their quotas. This is
  not a guarantee of proportional throughput across pool sizes and workloads.
- Control work is charged if it runs in the tenant thread group, but the gate never stops it. If
  it uses the entire share, the processing path can stay paused. The debt cap bounds the
  repayment time if no further charges arrive; it is not a minimum processing share.
- The partition actor's transition work is charged to the tenant, and runs while the processing
  path is paused. Transition steps that wait for a paused actor take until the refill.
- Making Raft's snapshot install asynchronous would let the snapshot store pause too.
- The gate covers actor dispatch and exporter background executors obtained from `Context`. It
  does not cover independent JVM threads or threads created outside the tenant group by exporter
  dependencies. Platform threads in the tenant group still count toward its measured CPU time.
- `isCpuBudgetExhausted()` reads the gate of the scheduler that runs the calling thread. Called
  from any other thread, it returns `false`.

