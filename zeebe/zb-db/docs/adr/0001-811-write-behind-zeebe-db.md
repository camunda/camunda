# Commit state to memory and write it to RocksDB in the background

**DRI**: Carlo Sana

**Status**: Accepted (8.11)

**Purpose**: Defines how the stream processor commits state without a RocksDB write for each
command, and which durability guarantee this costs.

**Audience**: Zeebe engineers who work on `zb-db`, the engine state or the broker, and AI agents
that reason about state durability.

## Context

The stream processor commits one RocksDB transaction for each command. Most of the state is
short-lived: the engine creates a job, an element instance or a timer and deletes it again within
seconds.
RocksDB already runs without a WAL in Zeebe, so runtime state is always rebuilt from the last
snapshot plus log replay. We want to skip the RocksDB writes for state that dies young.

## Decision

- **D1. Commit to memory and flush in the background.** A commit publishes its changes to an
  in-memory batch and returns. One writer thread for each DB seals the batch and writes it to
  RocksDB as one atomic write. A flush holds whole transactions only, so RocksDB always holds a
  transaction-consistent prefix. If the engine writes and deletes a key inside one flush window, the
  key never reaches RocksDB.
- **D2. Accept that unflushed commits exist only on the heap.** A crash loses them. Recovery
  rebuilds them from snapshot plus log, as it does for RocksDB without a WAL. A snapshot should
  wait for pending flushes or trigger one. This ADR does not require it, and the implementation
  does it in `createSnapshot`. Commits block when the pending bytes exceed `max-pending`. A dead
  writer fails the store for good.
- **D3. Wrap RocksDB through a raw-access SPI.** `RawAccessibleDb` exposes committed bytes from
  the RocksDB implementation. `WriteBehindZeebeDb` wraps only the runtime DB. Snapshot restore and
  bulk copies stay on plain RocksDB, because a bulk copy is one huge transaction.
- **D4. Defer encoding for values with a safe deep copy.** For `CopyableDbValue` writes, the
  batches and read cache hold a private object snapshot. A reader copies it into its own instance.
  The writer encodes only surviving puts. A read into a different class also uses the encoded form
  to preserve migration semantics. Other writes and values loaded from RocksDB stay in byte form.
- **D5. Serve reads in layers.** The order is: transaction writes, active and sealed batch as of a
  commit sequence, read cache, RocksDB. The cache holds only values that exist. A lookup of an
  absent key is not cached (see ADR 2).
- **D6. Scans read the unflushed batches lazily as of one commit.** A scan copies nothing when it
  opens.
- **D7. Opt-in and off by default.** The broker enables it through unified configuration.

## Alternatives considered

- **RocksDB tuning only.** The WAL is already off. Bigger memtables need more memory, and they do
  not eliminate the writes or the other costs of each commit.
- **A cache in front of RocksDB with synchronous writes.** This is close to the chosen design. We
  also need values to stay cached between transactions for a short time. This matters for
  job-driven processes. The chosen design gives this and also eliminates the writes.

## Consequences

- Up to `flush-delay` or `max-pending` of commits exists only on the heap.
- The default pending and cache budgets total 96 MB per partition on top of the RocksDB limit.
- A dead writer stops the partition until the DB reopens.
- Object snapshots must support concurrent copying and encoding without mutation. Their encoded
  length counts toward the memory budget but may underestimate retained heap.
- A change to the write, read or flush path needs an update of the module `README.md`.

## Source

[`README.md`](../../README.md) of this module. PRs #69232, #69234, #69247, #69254, #69326.
