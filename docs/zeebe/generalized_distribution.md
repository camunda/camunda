# Generalized distribution

As of Zeebe version 8.3 we have introduced a generic way to distribute commands to other partitions.
We felt the need to generalize this as we are seeing more feature requests that will require
distribution.

## Why do we need to distribute commands?

Zeebe is a distributed system. We have multiple partitions working together to achieve high
availability and performance.

When we deploy a new process this process must be available on all
partitions. If this is not the case we would only be able to start instances of this process on a
single partition. By distributing it instances can be started across all partitions.

Like deployed processes, other parts of the system also need to distribute the related entities.
Rather than build the same feature many times, we've built a generic solution that allows
distributing a command to other partitions.

## How do we distribute commands?

On a high-level we use commands and events to distribute commands. The image below provides a nice
overview of the flow of commands and events that are written during distribution.

Note that `CommandDistribution` records only exist on the partition that initiated the distribution.
The other partitions only receive the specific command that is distributed.

![Generalized distribution overview](assets/generalized_distribution.png)

The distribution starts when a processor calls the `distributeCommand` method on
the `CommandDistributionBehavior`. It needs to pass a key, which will be used to store the pending
distribution.
In general this should be the same as command that is getting distributed as it makes it possible to
correlate the two.

Once the method has been called we write a `CommandDistribution.STARTED` event. After this we will
write a `CommandDistribution.DISTRIBUTING` event for each of our other partitions. With this we can
keep track of what is distributed and to which partitions it is distributed.
The actual distribution to the other partitions is done using the `InterPartitionCommandSender`.
This sends an SBE message to the other partitions containing the command that's being distributed.

Every other partition will write the command to their log and process it. This will be the same
processor that's used on the distributing partition. As a result we must make sure we don't
distribute te command again! For this we have the `isCommandDistributed` method on
the `TypedRecord`. We can detect if a command is distributed by checking the key. Encoded within the
key is the partition id that generated it. If this doesn't match the partition id that is processing
the command, it has been distributed before.

> [!TIP]
> Typically, you want to implement `DistributedTypedRecordProcessor` rather than
> `TypedRecordProcessor` to differentiate between new and distributed commands in the processor.

At the end of processing the processor must acknowledge the distribution by calling
the `acknowledgeCommand` method on the `CommandDistributionBehavior`. This method will decode the
original partition id from the key and, similar to the distribution, will use
the `InterPartitionCommandSender` to send acknowledgement back to the original partition.

Once the original partition receives this message it writes the `CommandDistribution.ACKNOWLEDGE`
command to the log. When processing this it knows the distribution to a specific partition is
completed. Once all partitions acknowledged the distribution the `CommandDistribution.FINISHED`
event is written. This indicates the finalization of the distribution. At this point all the record
metadata and raw record value are removed from the state.
After `FINISHED`, the `CommandDistribution.COMPLETED` event is written. The two events differ
in what they mark:

- `FINISHED`: the distribution is done. Every partition received and processed the command, and
  acknowledged it.
- `COMPLETED`: the command's effect is done. Every partition also finished the work the command
  started there, for example draining running instances before a process definition is deleted.

A partition that still has work to do sets the `completionDeferred` flag on its `ACKNOWLEDGE`.
The distributing partition's `ACKNOWLEDGED` carries the flag and stores a pending completion for
that partition.
`COMPLETED` then waits until each such partition reports `COMPLETE_PARTITION`, a
single-partition distribution of its own that names the `distributionKey`. Each
`COMPLETE_PARTITION` writes `PARTITION_COMPLETED`, the last one `COMPLETED`. A
`COMPLETE_PARTITION` that overtakes the acknowledgement first acknowledges as deferred, then
completes.

The distributing partition names the work on the builder with `.deferCompletion(referenceKey)`,
which always defers its own share, see below; a distribution has at most one reference key.
Together with the distributed command's value type and intent, the reference key is the
distribution's reference. The distributing partition keeps the distribution indexed by its
reference from `COMPLETION_DEFERRED` until `COMPLETED`, also after its own `DEFERRAL_COMPLETED`, so
`findDistributionByReference(DistributionReference.of(valueType, intent, referenceKey))` finds a
distribution with that reference still running anywhere, e.g. to reject a request that conflicts
with it. It finds only distributions this partition started: as a receiver of another partition's
distribution, this partition defers under the same reference. The index entry is dropped on
`COMPLETED`, before the `onAllCompleted` command is processed; a feature that must reject
conflicting requests until its final step ran covers that window with its own state.

A receiving processor defers where the work starts, by acknowledging with
`acknowledgeCommand(command, Deferral.of(referenceKey))`: it defers, then acknowledges, so the
acknowledgement carries `completionDeferred`, also when a retried distribution is acknowledged
again while the work is open. `acknowledgeCommand(command)` acknowledges without deferring. Once
the work is done, it calls `completeDeferral(valueType, intent, referenceKey)`, which completes
every distribution deferred for that work. `COMPLETION_DEFERRED` and `DEFERRAL_COMPLETED` track the
deferral on the deferring partition. `Deferral` is never stored: the engine stores the work as a
`DistributionReference`, the command's value type and intent plus the reference key.

The distributing partition defers on the builder, with `.deferCompletion(referenceKey)` before
`distribute(...)`, and completes with the same `completeDeferral`. If it has no work of its own
left, it calls `completeDeferral` right after `distribute(...)`, in the same processing step; this
costs a `COMPLETION_DEFERRED` and a `DEFERRAL_COMPLETED` event. `COMPLETION_DEFERRED` follows
`STARTED` right away, so `COMPLETED` can never precede `STARTED`. Its share uses a pending completion
like any receiver's, which also tells whether its own work is still deferred. `completeDeferral`
completes it right away, without a `COMPLETE_PARTITION`, so every partition's share closes with
`PARTITION_COMPLETED`; if all other partitions are done, that step also writes `COMPLETED` and the
`onAllCompleted` command. If there is nothing to distribute, for example in a one-partition cluster,
`STARTED` is followed by `FINISH` right away, and `COMPLETED` waits for the completion.

### The `CommandDistributionRecord`

The diagram shows the flow of commands and events. What it doesn't highlight is the record that
belongs to these.

The `CommandDistributionRecord` is relatively simple. It contains the following properties:

#### Partition id

The value of the partition id depends on the `CommandDistributionIntent`:

- `STARTED`, `FINISHED` and `COMPLETED`: The partition id is equal to the distributing partition
- `ENQUEUED`, `DISTRIBUTING`, `ACKNOWLEDGE` and `ACKNOWLEDGED`: The partition id is equal to the
  partition that the command is distributed to.
- `COMPLETION_DEFERRED`, `DEFERRAL_COMPLETED`, `COMPLETE_PARTITION` and `PARTITION_COMPLETED`: The
  partition id is equal to the partition that deferred and completes its work, a receiver or the
  distributing partition itself; only receivers write `COMPLETE_PARTITION`.

#### Queue id

This property is optional (empty string indicates no queue id). It is set on the `ENQUEUED` and `STARTED` intents.
If it is set, the next property `queueInsertionKey` must be set as well.

#### Value type

The value is part of the record so we know what type of record we are distributing. We need this in
combination with the [command value](#command-value) to recreate the distributed record.

#### Intent

The intent is required during redistribution of the command. We must know what intent we should
distribute the command with.

#### Command value

The command value is the record which is getting distributed. This contains the actual data required
by the processor on the other partition.

#### Hooks

A distribution can carry up to one hook per trigger, set on the `CommandDistributionBehavior`
builder: `onAllAcknowledged(...)` and `onAllCompleted(...)`. To act on several things, let that one
command fan out. The distributing partition writes the hook command, keyed by the distribution key,
right after `FINISHED` (all acknowledged) or `COMPLETED` (all completed). `STARTED` stores
each hook per distribution and trigger, and the hook is removed when its trigger fires. In a
one-partition cluster nothing is distributed, and the hooks fire right away, as follow-ups of the
caller's command that inherit its follow-up metadata. If the distributing partition deferred its
completion, the distribution is started even without receivers: the `onAllAcknowledged` hook fires
after `FINISHED`, once all receivers acknowledged, or on the `FINISH` written right after `STARTED`
when there are none; the `onAllCompleted` hook waits for the completion.

#### Completion deferred

Set on `ACKNOWLEDGE` and carried over to `ACKNOWLEDGED`, false by default: the acknowledging
partition completes the command's work later and reports it with `COMPLETE_PARTITION`. A
distributing partition that predates the flag ignores it, which is safe, as no hook on it waits
for `COMPLETED`.

#### Reference key

Set on `COMPLETION_DEFERRED` and `DEFERRAL_COMPLETED`: the feature's identifier of the work; the
same reference key for the same command means the same work. For example, deleting a process
definition uses its `processDefinitionKey`.

Duplicate reference keys are expected, not an error:

- Distributions of the same command that defer the same reference key wait on the same work:
  `completeDeferral` completes all of this partition's deferrals with it, its own and those it
  received alike, e.g. deleting a process definition again while its
  first deletion is still running.
- Deferring the same work again for the same distribution, e.g. when a retried distribution is
  processed twice, does nothing.
- Deferring other work for a distribution that already deferred work logs an error and keeps the
  existing deferral; the command is still acknowledged. Throwing instead would leave the
  distributed command unacknowledged, so its sender would retry it forever and block its queue.
  The trade-off: the distribution and its `onAllCompleted` hook complete once the existing
  deferral's work is completed, not the newly given work.
- The same reference key for a different command (value type or intent) is different work.

The reference key must therefore identify the work uniquely for its command: if unrelated work
shares a key, completing one also completes the distributions waiting on the other, early and
without any error.

Contract for features that defer:

- **Every feature that defers MUST eventually call `completeDeferral` for the deferred work**, also
  when the work fails or is cancelled. Otherwise the distribution never completes, its
  `onAllCompleted` hook never runs, and its distribution and deferral state is never cleaned up.
- **Defer before completing.** `completeDeferral` completes only deferrals that exist when it is
  called; a call before the deferral is registered does nothing, nothing reports the miss, and the
  later deferral hangs the distribution. Typical trap: the work finishes in the same processing
  step and a shared "work finished" hook calls `completeDeferral` before
  `acknowledgeCommand(command, Deferral.of(key))` defers. On a receiver, defer only work that is
  still running after processing, otherwise acknowledge with `Deferral.none()`. On the
  distributing partition, which may defer even without work left, call `completeDeferral` only
  after `distribute(...)`. Test the case where the work finishes immediately.
- `acknowledgeCommand(command, deferral)` only defers for a distributed command and throws an
  `IllegalStateException` for a new one; the distributing partition defers on the builder instead.
  Deferring and acknowledging are one call, so a feature cannot acknowledge before it defers.
- The receiver must process a redistributed command idempotently and may only defer work that
  processing this command started. Deferring on a retry after an earlier plain `ACKNOWLEDGE` lets
  the distribution complete before that work: the late `ACKNOWLEDGE` and `COMPLETE_PARTITION` are
  rejected as `NOT_FOUND`.
- `completeDeferral` completes every distribution waiting on the work in one processing step: a
  receiver writes one `COMPLETE_PARTITION` per distribution, the distributing partition completes
  its own share inline. Keep the number of distributions waiting on the same work small, e.g. by
  rejecting re-requests while the work is open.

### Example

Partition 1 distributes a command to partitions 2 and 3, with an `onAllAcknowledged` and an
`onAllCompleted` hook. Partition 2 is done once it processed the command. Partition 3 still has
work to do, so it defers its completion and reports it later.

```mermaid
sequenceDiagram
    participant P1 as Partition 1 (distributing)
    participant P2 as Partition 2
    participant P3 as Partition 3
    P1->>P2: distribute command
    P1->>P3: distribute command
    P2->>P1: ACKNOWLEDGE
    P3->>P1: ACKNOWLEDGE (completionDeferred)
    Note over P1: FINISHED, onAllAcknowledged hook
    Note over P3: finishes its work
    P3->>P1: COMPLETE_PARTITION (distributionKey)
    Note over P1: PARTITION_COMPLETED, COMPLETED, onAllCompleted hook
    P1->>P3: ACKNOWLEDGE (of the COMPLETE_PARTITION)
```

Without a deferring partition, processing `FINISH` writes `FINISHED`, the `onAllAcknowledged` hook
command, `COMPLETED` and the `onAllCompleted` hook command at once.

### Partition scaling

- The receivers are fixed at `STARTED`, from `routingInfo.desiredPartitions()`. A partition added
  later never takes part, so `COMPLETED` covers only the partitions that existed at `STARTED`.
- A new partition starts from partition 1's snapshot with global state only, without
  partition-local state: no distribution or deferral rows, no instances. A feature whose effect the
  new partition inherits through the snapshot must make it consistent at bootstrap, as process
  deletion does for draining definitions in `ScaleMarkPartitionBootstrappedProcessor`.
- A distribution started during scaling also targets the scaling partition. Sending to it is held
  until it is bootstrapped, so `FINISHED` and `COMPLETED` wait for the bootstrap.
- A new partition may get the effect twice, through the snapshot and the retried command, so
  receivers must be idempotent. While its deferred work is open, a re-acknowledged retry still
  carries `completionDeferred`.

### Ordered distribution

In some cases we need to distribute commands in a specific order. For this we have the option to specify a queue id.

```java
void distributeInOrder() {
  commandDistributionBehavior
    .withKey(firstDistributionKey)
    .inQueue("my-queue")
    .distribute(firstCommand);
  commandDistributionBehavior
    .withKey(secondDistributionKey)
    .inQueue("my-queue")
    .distribute(secondCommand);
}
```

Command distributions submitted with the same queue will be distributed in the natural sort order of their distribution key.
The queue is maintained per receiving partition.
This way we can ensure that all partitions process distributed commands in the correct order, while preventing that partial unavailability, for example just one partition not processing, does not block progress for other partitions.

It is the caller's responsibility to ensure that the queue id is unique.
Using different queue ids per partition or conversely maintaining order across partitions is not supported.

### Redistributing

A command distribution means we have network traffic between partition. Where there's network
traffic there's a chance of failure. If this happens we need a way to redistribute the command. For
this we have the `CommandRedistributionScheduler`.

As shown in the diagram we store multiple things in the state. First there's the record metadata and
the raw record value. Next there's a pending command distribution. Both of these are used during
redistribution of a command.

Every 10 seconds we check if there are any pending command distributions. If there are it means we
did not receive an acknowledgement for one of our distributions. We will read the record metadata
and the raw record value from the state and resend the distribution in hopes we will get an
acknowledgement this time.

If we don't receive a response after the first retry, we don't want to keep spamming distributions.
Because of this we introduced a backoff mechanism. After every retry we will double the
redistribution interval. This means that the first retry is done after max. 10 seconds. The second
will be 20 seconds after this, the third 40 seconds after that and so on. This goes on until we've
reached a maximum interval of 5 minutes.

**Note** It is important to realise that this could result in a partition receiving a distribution
more than once. This means the processor must always be idempotent!

### Pausing redistribution

In some cases we want to pause the redistribution of commands. This can be useful when a partition
is under heavy load, and we want to prevent it from receiving more commands.

To pause command redistribution we can set the `ZEEBE_BROKER_EXPERIMENTAL_ENGINE_DISTRIBUTION_PAUSECOMMANDDISTRIBUTION`
(i.e. `zeebe.broker.experimental.engine.distribution.pauseCommandDistribution`) flag to `true` and
restart the brokers. This will prevent the `CommandRedistributionScheduler` from scheduling the retry cycle
and allow an engineer to investigate any issues.

#### Configuring retry intervals

The retry intervals can be configured to better suit different environments:

- **Redistribution Interval**: The initial redistribution interval (default: 10 seconds) can be configured using
  `ZEEBE_BROKER_EXPERIMENTAL_ENGINE_DISTRIBUTION_REDISTRIBUTIONINTERVAL` or
  `zeebe.broker.experimental.engine.distribution.redistributionInterval`.

- **Maximum Backoff Duration**: The maximum backoff duration (default: 5 minutes) can be configured using
  `ZEEBE_BROKER_EXPERIMENTAL_ENGINE_DISTRIBUTION_MAXBACKOFFDURATION` or
  `zeebe.broker.experimental.engine.distribution.maxBackoffDuration`.

This allows operators to tune the retry behavior for incident response, performance optimization, or testing scenarios.
