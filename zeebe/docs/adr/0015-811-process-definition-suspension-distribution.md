# Process definition suspension decided once on the deployment partition, distributed in the deployment queue

**DRI**: Kristin Komschow

**Status**: Accepted (8.11)

**Purpose**: Defines how suspending and resuming a process definition reaches every partition,
which partition decides what changes, and how the running instances follow the definition.

**Audience**: Zeebe engine engineers and AI agents working on process definition suspension, command
distribution, or the instance cascade of suspend and resume.

## Context

Process instances can be created on any partition, so every partition must know which process
definition versions are suspended. Suspend and resume requests resolve to one or more versions
(one by key or by BPMN process ID and version, all by BPMN process ID only) and are authorized
against `SUSPEND_PROCESS_DEFINITION`. The deployments of those versions, the suspension requests,
and authorization changes all reach the partitions through command distribution, which orders
commands only within one queue from one sending partition.

A request can also set `includeProcessInstances`, to suspend the running instances of the resolved
versions or resume their suspended instances. Instances live on all partitions and are found
through secondary storage, like the items of any batch operation.

The outcome: the deployment partition alone resolves, authorizes and applies a request, then
distributes it in the `DEPLOYMENT` queue. The other partitions change exactly the versions it
changed, in the order it processed them. With `includeProcessInstances`, a batch operation changes
the instances once every partition applied the request.

## Decision

**D1. Suspend and resume requests always go to the deployment partition.**
The gateway sends both requests to partition 1, like deployments, instead of round-robin. A single
deciding partition gives every change one source and one order.

**D2. The deployment partition distributes the command in the `DEPLOYMENT` queue.**
Distributions in one queue are applied in order on every partition. Deployments and deletions of
process definitions are processed on partition 1 too (a deletion is routed by its definition key),
so they share that queue. While one leader of the deployment partition sends them, a suspension
therefore never overtakes the deployment or deletion of its version, and a suspend and a later
resume of the same version are applied in that order everywhere.

**D3. Versions are resolved, authorized and checked once, on the deployment partition.**
The distributed command carries the resolved versions with their outcomes. The other partitions
change exactly the versions the deployment partition changed, and do not resolve, authorize or
check their state again: by D2, their versions are in the state the deployment partition saw.
Authorization changes travel on the `IDENTITY` queue with no ordering against `DEPLOYMENT`, so
deciding again on each partition could apply a request on only some of them.

**D4. A request that changes no version is not distributed, unless it includes the instances.**
If every resolved version already has the requested state on the deployment partition, nothing
changes, and by D2 the other partitions are in the same state, so there is nothing to send. A
request with `includeProcessInstances` is distributed anyway: by D2, its batch (D7) then waits
behind an earlier suspension of the same versions that is still on its way.

**D5. A distributed copy is acknowledged only when it is rejected for an expected reason.**
An expected rejection, such as a batch that exceeds the maximum size, would happen on every attempt,
so it is acknowledged and doesn't block the queue. An unexpected failure is not acknowledged: the
copy is sent again until it applies, and blocks the `DEPLOYMENT` queue in the meantime. A visibly
stuck queue is preferred over a partition that silently keeps the previous state.

**D6. The response does not wait for the other partitions.**
A request is answered once the deployment partition has applied it. Until another partition has
applied the distributed command, it still treats the version as before: it accepts new instances
of a suspended version, or rejects new instances of a resumed one.

**D7. The instances follow through a batch operation, created once every partition applied the request.**
The deployment partition distributes the request with an `onAllAcknowledged` hook that writes the
command creating the batch once every partition acknowledged the request, or right away on a
single partition. Only then can no partition create new instances of these versions while the
batch collects its items. The deployment partition reserves the batch key before any other key of
the request, so the response can return it and replay, which restores the key generator from
record keys, moves past it before the batch exists. Only the deployment partition creates the
batch, so there is exactly one.

**D8. The batch runs with anonymous authentication; the caller's permissions are checked up front.**
The batch command is written by the engine, which has the caller's claims but not the
authentication a batch record stores, so the batch runs anonymously, like history deletion. The
deployment partition therefore checks before any change what the batch items would otherwise
check: `SUSPEND_PROCESS_INSTANCE` on the definition, and `CREATE` or
`CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE` on `BATCH`. A missing permission rejects the
whole request.

**D9. The batch selects the instances of the versions in the target state or draining.**
A request for a single version selects them by its key. A request for all versions selects them by
the keys of the resolved versions and of the versions the deployment partition already deleted
while other partitions still drain them, restricted to the BPMN process ID and tenant.

Versions already in the target state are included, so repeating a request picks up instances an
earlier batch missed and interleaved requests converge.

A request for a single draining version is rejected, but a request for all versions includes the
instances of draining versions. Otherwise, an instance suspended before its version started draining
could only be resumed one at a time. Suspending an instance of a draining version holds up the
deletion of that version until the instance is resumed.

By design of [process definition deletion](https://github.com/camunda/camunda/issues/55930), each
partition removes a draining version once its own last instance ends, without waiting for the
others. The deployment partition then can't resolve the version anymore, but it keeps the version's
key until every partition reported its drain. It doesn't keep the version's BPMN process ID, tenant
or version, so the batch also matches on the ID and tenant. Keys the deployment partition still
knows are either resolved or of another process, so only the unknown ones are added. Versions
deployed after the request have new keys, so they stay out. The response lists only the versions
the deployment partition resolved, so it can omit a version whose instances are in the batch. We
accept this limitation.

## Alternatives considered

- **Distribute from whichever partition receives the request.** Queues are only ordered per sending
  partition, so a suspend and a resume sent through different partitions could be applied in
  opposite orders, and a suspension could reach a partition before its version's deployment.
- **Re-resolve and re-authorize the distributed command on every partition.** Each partition would
  check the permission against its own authorization state, which can briefly differ from the
  deployment partition's because authorization changes travel on the separate `IDENTITY` queue, so
  a request could be applied on only some partitions.
- **Acknowledge every distributed copy, also after an unexpected failure.** Keeps the `DEPLOYMENT`
  queue moving, but finishes the distribution as a success while the partition keeps the previous
  state, with no signal that the partitions diverged.
- **Respond only after all partitions acknowledge.** Closes the window of D6, but ties every
  request's latency to the slowest partition, fails requests while any partition is unavailable,
  and needs a response path the engine doesn't have for distributed commands.
- **Create the batch once the whole `DEPLOYMENT` queue is distributed.** Waits for unrelated
  deployments and suspensions queued behind the request, so their distribution delays the batch.
- **Create the batch right away and let each partition wait for its local suspension.** A batch
  that waits on one partition blocks every other batch operation on that partition.
- **Let each partition report back to the deployment partition, like process deletion.** Duplicates
  what the acknowledgement of the distribution already provides.
- **Select all versions by BPMN process ID and a version cap.** Needs no pending deletion keys, but
  secondary storage has no index on the instances' process ID, and RDBMS filters the version on the
  joined definition, which misses instances exported before their definition. On case-insensitive
  collations, the ID would also match a process whose ID differs only in case.
- **Keep deleted versions on the deployment partition until every partition has drained them.** The
  response could then list them, but this needs extra state just to make the response complete.

## Consequences

- Suspend and resume throughput is bound to the deployment partition, like deployments.
- New instances of a just-suspended version can still start on other partitions for the duration of
  the distribution; callers that need a hard stop must account for this window.
- A distributed copy that fails unexpectedly on every attempt blocks the `DEPLOYMENT` queue, and
  with it the distribution of later deployments, until the cause is fixed.
- The order of D2 is limited by command distribution itself: receivers don't drop late copies, so
  a copy sent again by a previous leader of the deployment partition can arrive after a newer
  command and be applied after it. This applies to every distributed command, not only to
  suspension.
- Partitions added by scale-up get the suspended versions from the bootstrap snapshot, since the
  suspended marker lives in a global column family; they don't depend on this distribution.
- Only the deployment partition creates the instance batch (D7), never a partition applying the
  distributed command, or one batch would be created per partition.
- Instances not yet exported to secondary storage are missed; repeating the request picks them up.
- The batch key in the response is not found until every partition acknowledged the request.
- Resume can't tell instances suspended with their definition from instances suspended one at a
  time, so it resumes both.

## Source

- [Distribute process definition suspend/resume to all partitions (#65686)](https://github.com/camunda/camunda/issues/65686)
- [Suspend and resume running instances together with the process definition (#65707)](https://github.com/camunda/camunda/issues/65707)
- [feat: distribute process definition suspend and resume to all partitions (#70546)](https://github.com/camunda/camunda/pull/70546)
- [feat: suspend and resume running instances together with the process definition (#71633)](https://github.com/camunda/camunda/pull/71633)

