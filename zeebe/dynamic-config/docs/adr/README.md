# Dynamic Config ADRs

Architecture Decision Records scoped to the `zeebe/dynamic-config` module. These are
module-scoped decisions; see the [top-level ADR README](../../../../docs/adr/README.md) for the
tier structure and cross-cutting ADRs.

## Index

|                             ADR                             |                                    Decision                                     |
|-------------------------------------------------------------|---------------------------------------------------------------------------------|
| [0001](0001-multi-partition-group-cluster-configuration.md) | Extend dynamic cluster configuration to support multiple named partition groups |
| [0002](0002-dependency-graph-partition-group-changes.md)    | Model partition-group changes as a dependency graph, scoped to one group        |
| [0003](0003-811-bounded-repair-on-tenant-addition.md)       | Allow bounded replica relocation when adding a tenant                           |

