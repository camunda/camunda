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

### The `CommandDistributionRecord`

The diagram shows the flow of commands and events. What it doesn't highlight is the record that
belongs to these.

The `CommandDistributionRecord` is relatively simple. It contains the following properties:

#### Partition id

The value of the partition id depends on the `CommandDistributionIntent`:

- `STARTED`, `FINISHED` and `COMPLETED`: The partition id is equal to the distributing partition
- `ENQUEUED`, `DISTRIBUTING`, `ACKNOWLEDGE`, `ACKNOWLEDGED`, `COMPLETE_PARTITION` and
  `PARTITION_COMPLETED`: The partition id is equal to the partition that the command is distributed to.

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
caller's command that inherit its follow-up metadata.

#### Completion deferred

Set on `ACKNOWLEDGE` and carried over to `ACKNOWLEDGED`, false by default: the acknowledging
partition completes the command's work later and reports it with `COMPLETE_PARTITION`. A
distributing partition that predates the flag ignores it, which is safe, as no hook on it waits
for `COMPLETED`.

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
