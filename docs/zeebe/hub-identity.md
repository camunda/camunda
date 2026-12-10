# Hub-managed identity data

An Orchestration Cluster (OC) either manages its identity data locally or receives it from Hub.
This document describes how Hub distributes identity data to OCs and how the engine applies it.
The decisions behind the engine design are recorded in
[ADR 0014](../../zeebe/docs/adr/0014-811-hub-managed-identity-policy-updates.md).

The overall architecture of the identity fan-out from Hub is described in the
[arc42 documentation of centralized IAM management via Hub](https://github.com/camunda/pdp-initiative-ea-identity--access-at-scale/tree/main/centralized-iam-management-via-hub/arc42)
(internal, until it has its final place).

## Solution architecture

### Terms

|      Term       |                                                                                                              Meaning                                                                                                               |
|-----------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Policy          | The identity data that authorizes access in an OC: tenants, roles, groups, mapping rules, memberships and authorizations. Users and clients are not entities; they appear only as members and authorization owners.                |
| Policy version  | A number Hub assigns to each committed state of a policy. It starts at 1 and only grows.                                                                                                                                           |
| PolicySet       | The complete policy of one target at one policy version, as Hub holds it.                                                                                                                                                          |
| PolicyChangeSet | The unit Hub sends to an OC through the Hub client: the upserts and deletions up to a target policy version, and the Hub sequence it was polled up to.                                                                             |
| Hub sequence    | The polling cursor of the Hub client. Hub sends its events, of every type, in one sequence per physical tenant. Partition 1 stores up to which sequence every event is handled, applied or rejected, and resumes polling after it. |

A `PolicyChangeSet` always contains exactly the upserts and deletions that turn version `n-x` into
version `n`. It may aggregate more than one version change.

The change set defines a fixed apply order, which the OC follows:

1. Upsert tenants, roles, groups and mapping rules.
2. Upsert memberships.
3. Upsert authorizations.
4. Delete authorizations.
5. Delete memberships.
6. Delete mapping rules, groups, roles and tenants.

A change set for a policy version that is already applied is rejected, so a repeated delivery has
no effect. So is a change set whose Hub sequence is already applied or rejected: a rejection is
final, and its sequence is not tried again.

### Modes

Each physical tenant runs in one of two modes. The modes are not mixed. For now, the mode is a
feature flag, `camunda.hub.managed`, and nothing about it is stored. Set at the root, it applies to
every physical tenant; `camunda.physical-tenants.<id>.hub.managed` sets it for one physical tenant.
`hub.target` names the physical tenant in the feed of Hub. Every hub-managed physical tenant must
set one, as there is no default, and no two of them may share it. Like the flag, a target set at
the root applies to every physical tenant that does not set its own, so set it at the root only
with one hub-managed physical tenant. `camunda.hub.base-url` says where Hub is, for the
whole cluster, and `camunda.hub.fanout.poll-wait` and `camunda.hub.fanout.backoff` set how the
cluster polls the feed of Hub. While the flag is `true`, identity setup creates nothing, and the
engine creates no initial admin user and rejects every tenant, role, group, mapping rule,
authorization and user command that is not part of a policy update, such as one sent through the
identity APIs. The flag may change on a restart: turning it off keeps the identity data the
physical tenant has, and identity setup runs again; turning it on may conflict with local identity
data. This is acceptable only during development.

|      Mode       |                                       Who writes identity data                                       | Policy version of the data |
|-----------------|------------------------------------------------------------------------------------------------------|----------------------------|
| **Local**       | The identity APIs of the OC, as without Hub.                                                         | Always 0                   |
| **Hub managed** | Hub, through policy updates. The OC only projects the policy; it is not the source of identity data. | 1 or more                  |

The engine supports both modes with the same state and processors. A local physical tenant never
leaves version 0, and its state has exactly the layout it had before policy versioning.

### Distribution

Every physical tenant has its own partition set, and each set has its own partition 1. In
hub-managed mode, the leader of partition 1 uses the Hub client library to long-poll Hub, starting
after the last applied or rejected Hub sequence. Partition 1 stores the type and status of its Hub
events in the `HUB_EVENT` column family. The status is one of:

- `BUFFERING`: the event is received, and its chunks are being collected.
- `APPLYING`: the event is being applied.
- `ERROR`: something went wrong on the side of the OC, for example the chunks of an update do not
  fit together; the event may be tried again under the same Hub sequence.
- `CANCELED`: the event was canceled while buffering; it may be tried again.
- `APPLIED`: the event is applied; the Hub sequence moves past it.
- `REJECTED`: the content of the event cannot be applied, for a reason a retry would not change;
  the Hub sequence moves past it. `REJECT` sets it, and so does an update with an identity command
  that cannot be applied.

While an update is open, the client does not poll the next change set; how the client learns that
the update is applied is an open question of the ADR. The engine distributes each update to the
other partitions of the same physical tenant.

```mermaid
flowchart LR
  Hub[(Hub<br/>PolicySets per target)]

  subgraph OC1[Orchestration Cluster 1]
    direction TB
    subgraph OC1A[Physical tenant A]
      A1[Partition 1<br/>Hub client] -->|identity queue| A2[Partitions 2..n]
    end
    subgraph OC1B[Physical tenant B]
      B1[Partition 1<br/>Hub client] -->|identity queue| B2[Partitions 2..n]
    end
  end

  subgraph OC2[Orchestration Cluster 2]
    direction TB
    subgraph OC2C[Physical tenant C]
      C1[Partition 1<br/>Hub client] -->|identity queue| C2[Partitions 2..n]
    end
    subgraph OC2D[Physical tenant D]
      D1[Partition 1<br/>Hub client] -->|identity queue| D2[Partitions 2..n]
    end
  end

  A1 -. long-poll PolicyChangeSet .-> Hub
  B1 -. long-poll PolicyChangeSet .-> Hub
  C1 -. long-poll PolicyChangeSet .-> Hub
  D1 -. long-poll PolicyChangeSet .-> Hub
```

## Technical architecture in the OC

### Overview

A policy update passes through four steps. Steps 2 to 4 run in the engine of partition 1, which
coordinates the update. Policy update records are only ever processed on partition 1; the other
partitions only receive identity commands and the final version commit.

1. **Receive and split.** The Hub client hands the change set to the transformer in the broker,
   which maps the Hub DTOs to records. It accepts the update only while the broker leads
   partition 1. The transformer splits the change set into chunks and writes one `APPEND_CHUNK`
   command per chunk to the log.
2. **Buffer.** The engine stores each chunk in RocksDB until all chunks of the update are there.
3. **Apply.** The engine applies the buffered chunks one at a time. Each chunk becomes ordinary
   identity commands, written at the update's policy version. The existing identity processors
   handle them and distribute them to the other partitions.
4. **Commit.** After the last chunk, the engine commits the new policy version on partition 1 and
   distributes the commit. Only then does the new policy become visible.

```mermaid
flowchart LR
  Hub[(Hub)] -->|PolicyChangeSet| Client[Hub client]
  Client --> Transformer[Transformer<br/>map and split]
  Transformer -->|APPEND_CHUNK x n| Log[(Log of partition 1)]
  Log --> Buffer[Chunk buffer<br/>RocksDB]
  Buffer -->|all chunks there| Apply[APPLY one chunk per command]
  Apply -->|identity commands<br/>at version v| Identity[Identity processors]
  Identity -->|identity queue| Others[Partitions 2..n]
  Apply -->|last chunk| Commit[COMMIT_VERSION v]
  Commit -->|identity queue| Others
```

### Splitting

A record and the event batch of one command are each limited to 4 MB, while a change set can be far
larger. The transformer keeps every chunk under a configurable byte budget:

- A chunk holds only whole entities; an entity is never split. An entity larger than the budget
  gets a chunk of its own.
- The size of an entity is its msgpack length plus a fixed margin, so the estimate stays above the
  size it takes in the chunk.
- Chunks never mix apply phases, and they are ordered by the apply order. So the chunk index is also
  the apply order.

A small change set results in a single chunk.

### Buffering and applying

```mermaid
sequenceDiagram
  participant T as Transformer
  participant P1 as Partition 1 engine
  participant DB as RocksDB (partition 1)
  participant Pn as Partitions 2..n

  loop every chunk
    T ->> P1: APPEND_CHUNK(i of n, version v)
    P1 ->> DB: CHUNK_APPENDED: store chunk i
  end
  Note over P1: last chunk received
  loop every chunk, in apply order
    P1 ->> DB: read chunk i
    P1 ->> P1: identity commands at version v
    P1 -->> Pn: distribute identity commands (identity queue)
    P1 ->> DB: APPLIED: chunk i done
  end
  P1 ->> P1: COMMIT_VERSION(v) → VERSION_COMMITTED
  P1 -->> Pn: distribute COMMIT_VERSION(v) (identity queue)
  Pn ->> Pn: VERSION_COMMITTED
```

- **Buffering.** The chunks are stored on partition 1 under the update's `updateId`. They are not
  applied before the last chunk arrives, so a partially received update never changes identity
  data. The transformer writes the chunks of an update one after another, in index order, and the
  log keeps that order. Partition 1 checks each chunk against the open update:

  - The chunk's `seqNo` is at or below the last applied or rejected Hub sequence: the chunk is
    rejected. Its event is already finished, so no update is opened or failed, and the event is not
    handled twice. This covers chunks that a previous leader wrote before it stepped down. A chunk
    of an event in progress, in `ERROR` or `CANCELED` is accepted.
  - No update is open and the chunk is not chunk 0: the chunk is rejected.
  - Another update is open: the chunk is rejected. The open update is not changed.
  - The chunk has a different `policyId`, `policyVersion`, `basePolicyVersion`, `seqNo` or
    `chunkCount` than its update, or it is not the next chunk (a chunk received again or a skipped
    chunk): the update ends with `FAILED`, which removes its chunks, and the chunk is rejected.
    The sender of the chunks caused this, not the Hub event, so the event is marked `ERROR` and
    may be sent again.

  Once every chunk is buffered, the update is being applied, and its identity commands cannot be
  undone. A chunk of it is then only rejected, whatever is wrong with it, and the chunk does not
  end the update.

  So the buffered chunks are exactly chunks 0 to `chunkCount - 1`, and an update has all its chunks
  once as many chunks are buffered as its `chunkCount`.

  A `CANCEL` command for the open update ends it with `CANCELED` while it still receives chunks:
  its chunks are removed, and its Hub event may be tried again under a new `updateId`. Once the
  update is being applied, `CANCEL` is rejected, and the update runs to its end. `CANCEL` for an
  update that is not open is rejected.

- **One chunk per `APPLY_CHUNK`.** Each `APPLY_CHUNK` command applies exactly one chunk and then writes the next
  `APPLY_CHUNK`. This bounds the batch of the `APPLY_CHUNK` command itself. Each identity command it writes is
  processed in its own batch, which includes its cascades: deleting a role, for example, also
  removes its memberships and owned authorizations. The chunk budget does not bound those.

- **Reuse of identity commands.** A chunk becomes the existing identity commands, for example
  `RoleIntent.CREATE` or `UPDATE`, `GroupIntent.ADD_ENTITY` or `AuthorizationIntent.DELETE`. An
  upsert of an existing entity becomes an update, and an authorization upsert is reconciled to the
  exact permission set of its key. The commands are internal commands without request metadata, so
  they bypass the authorization check of the requesting user. They carry the update's
  `policyVersion`, so every exported identity record shows which policy version it belongs to.

- **Rejected identity commands.** The commands also carry the update's key as their
  `internalOperationReference`. When an identity processor rejects a command because it cannot be
  applied, for example adding a member to a missing role, the update ends with `REJECTED`, naming
  the command and the rejection, and its Hub event is finished. Its remaining commands and the
  version commit are then rejected. A command that asks for what is already the case, like
  deleting a missing role or adding an existing membership, is only rejected, and the update goes
  on. An unexpected error in an identity processor ends the update with `FAILED` instead, so the
  change set may be written again. Commands already applied stay applied. See decision D11 of the
  [ADR](../../zeebe/docs/adr/0014-811-hub-managed-identity-policy-updates.md).

- **Distribution.** The identity processors distribute each command to all other partitions on the
  `IDENTITY` distribution queue, as they do for commands from the identity APIs. A queue delivers in
  order to each partition.

- **One update at a time.** The Hub client does not hand over a new change set while an update is
  open. Partition 1 rejects a chunk of another update while one is open.

The buffer uses two column families on partition 1:

|     Column family     |         Key         |                                           Value                                           |
|-----------------------|---------------------|-------------------------------------------------------------------------------------------|
| `POLICY_UPDATE`       | `updateId`          | The open update: policy version, seqNo, chunk count, received and applied chunks, status. |
| `POLICY_UPDATE_CHUNK` | (`updateId`, index) | A buffered chunk.                                                                         |

### Version commit

The last `APPLY_CHUNK` writes the `COMMIT_VERSION` command. Partition 1 processes it first and writes
`VERSION_COMMITTED`, which sets its current policy version, marks its Hub sequence as handled and
removes all buffered updates and their chunks. It then distributes the command on the `IDENTITY`
queue. Because the update's identity commands were distributed on the same queue before, every
partition commits only after it has applied the whole update. The commit does not check that the
version is newer: the first `APPEND_CHUNK` of an update does that before anything is buffered.

The commit of a version automatically invalidates the identity caches of the engine.

Partitions commit independently, so for a short time some partitions may still authorize with the
old policy while others already use the new one.

## Records and intents

All policy update records share one value type, `ValueType.POLICY_UPDATE`, with the record value
`PolicyUpdateRecordValue`. Only `APPEND_CHUNK` transports policy data: it carries one chunk. The
other intents control the update and carry only its identifiers.

|          Property          |                                                         Content                                                          |
|----------------------------|--------------------------------------------------------------------------------------------------------------------------|
| `policyId`                 | The ID of the policy.                                                                                                    |
| `policyVersion`            | The version the update establishes.                                                                                      |
| `basePolicyVersion`        | The base version this update is derived from.                                                                            |
| `seqNo`                    | The Hub sequence the change set was polled up to.                                                                        |
| `updateId`                 | A grouping identifier for the chunks of one update, defined by the transformer.                                          |
| `chunkIndex`, `chunkCount` | Position of the chunk and the total number of chunks.                                                                    |
| Upserts                    | `tenants`, `roles`, `groups`, `mappingRules`, `authorizations` (the existing identity record values), and `memberships`. |
| Deletes                    | `deletes` (entity type and ID), `membershipDeletes` and `authorizationDeletes`.                                          |
| `errorMessage`             | An error message if the update failed.                                                                                   |

A membership is a `PolicyMembershipEntryValue`: target type and ID (tenant, role or group), member
type and ID.

|       Intent        |  Kind   |                                              Usage                                              |
|---------------------|---------|-------------------------------------------------------------------------------------------------|
| `APPEND_CHUNK`      | Command | Written by the transformer, one per chunk. Validated and buffered.                              |
| `CHUNK_APPENDED`    | Event   | A chunk is stored. After the last chunk, the processor writes the first `APPLY_CHUNK`.          |
| `APPLY_CHUNK`       | Command | Internal follow-up. Applies the next buffered chunk.                                            |
| `CHUNK_APPLIED`     | Event   | A chunk is applied.                                                                             |
| `COMMIT_VERSION`    | Command | Internal follow-up after the last chunk; distributed to all partitions on the `IDENTITY` queue. |
| `VERSION_COMMITTED` | Event   | The partition's current policy version is set; the new policy becomes visible.                  |
| `CANCEL`            | Command | Cancels the open update while it still receives chunks, e.g. one a previous leader left.        |
| `CANCELED`          | Event   | An open update was discarded; its buffered chunks are removed.                                  |
| `FAILED`            | Event   | An update failed, for example because it is invalid; its buffered chunks are removed.           |
| `REJECT`            | Command | Written by partition 1 for a change set it cannot write as an update; followed by `REJECTED`.   |
| `REJECTED`          | Event   | A change set cannot be applied; its chunks are removed and its Hub event is `REJECTED`.         |

The identity record values (`TenantRecordValue`, `RoleRecordValue`, `GroupRecordValue`,
`MappingRuleRecordValue`, `AuthorizationRecordValue`) carry an optional `policyVersion`, default 0.
Records without it read as version 0.

## Two-phase commit in the engine

An update can span many commands and many partitions, but it must become visible all at once. The
engine therefore writes the update first (phase 1) and makes it visible with a single version commit
per partition (phase 2).

### Versioned identity state

The identity column families keep every version of an entity side by side. The policy version is
the last part of the key:

|                 Column family                 |                        Key                        |
|-----------------------------------------------|---------------------------------------------------|
| `ROLES`, `TENANTS`, `GROUPS`                  | (ID, version)                                     |
| `MAPPING_RULES`                               | (claim name, claim value, version)                |
| `CLAIM_BY_ID`                                 | (mapping rule ID, version)                        |
| `RELATIONS_BY_ENTITY`, `ENTITIES_BY_RELATION` | (entity, relation, version)                       |
| `AUTHORIZATIONS`                              | (authorization key, version)                      |
| `AUTHORIZATION_KEYS_BY_OWNER`, `PERMISSIONS`  | (owner, version), (owner, resource type, version) |

- **Deletes are tombstones.** A delete writes a row with `deleted` set, instead of removing the row.
  A removed membership is stored with status `REMOVED`.
- **Lookup rows are copied on write.** `AUTHORIZATION_KEYS_BY_OWNER` (the authorization keys of an
  owner) and `PERMISSIONS` (the permissions of an owner per resource type) each combine several
  authorizations in one row. When an authorization changes, the row is copied to the new version
  first and then changed there.
- **Backwards compatible.** The key uses `DbVersionedKey`, which writes no suffix for version 0.
  A version-0 key is byte-identical to the key without a version, and the new value properties
  have defaults. A membership row stores `0xFF` for `ACTIVE`, the byte the earlier `DbNil` value
  wrote. Existing data therefore reads as version 0 without a migration, and local mode keeps
  writing that layout.

### Reading

A partition's current policy version is stored in `POLICY`. A read returns the latest version
of an entity that is not newer than the visible version, and treats a tombstone as absent:

```
visible = max(current policy version, policyVersion of the command)
```

- **Authorization checks** come from commands without a policy version, so they only see the
  committed version. Rows of an update in progress stay invisible to them.
- **The update's own commands** carry the update's version, so the update reads its own writes.
  The identity processors need this for their checks against the state: adding a member to a role
  that an earlier chunk created, deciding whether an upsert creates or updates an entity,
  reconciling an authorization with its permissions at version v, and finding the memberships a
  delete cascades to.
- **At version 0**, which is always the case in local mode, a read is a point lookup on the
  unversioned key.

### Commit

`VERSION_COMMITTED` is the commit. Until a partition processes it, the update's rows exist in that
partition's state but no authorization check sees them. A version that is never committed stays
invisible.

The committed policy of a partition is stored in the `POLICY` column family under a constant key:

|    Property     |                   Content                    |
|-----------------|----------------------------------------------|
| `policyId`      | The ID of the policy.                        |
| `policyVersion` | The current policy version of the partition. |
| `seqNo`         | The Hub sequence of that version.            |

### Cleanup

#### PolicyUpdate State

Only the last `PolicyUpdateRecordValue` of an update is kept in the `POLICY_UPDATE_ASSEMBLY` column family.

All chunks of a policy update are removed when
- the version is committed, so they do not accumulate
- an update is canceled, so a stuck update does not block the next one
- an update failed or was rejected, so a broken update does not block the next one

#### Identity State

When a new policy version is committed, the old versions are deleted in the identity related entity
columns. In case of tombstones, the tombstone itself will be deleted so the whole entity is removed
from the state.

## Open points

The [ADR](../../zeebe/docs/adr/0014-811-hub-managed-identity-policy-updates.md) tracks these as open
questions, with options:

- **Pausing the polling.** The Hub client has to learn that an update is applied, rejected or has
  failed.
- **Event in progress after a leader change.** Partition 1 stores whether the event in progress is
  buffering or applying, so a new leader knows how far it got. How it continues from there is open.
- **Retrying an event in `ERROR`.** A failed update marks its event `ERROR`. If the cause is a bug
  in the sender, every retry fails the same way; the retries need a back-off, and the stuck
  sequence needs to be visible.

