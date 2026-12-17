# Monitor CPU capacity on a Zeebe broker

With `camunda.system.cpu-allocation.mode: fixed`, scrape each broker's Prometheus endpoint.
The following gauges describe **assigned capacity**, not CPU usage. They have no `physicalTenant`
label. Use the scrape target's `instance` or `pod` label to identify the broker. With `mode: none`
(the default), the gauges are absent.

|              Prometheus gauge              |                                            Meaning                                            |
|--------------------------------------------|-----------------------------------------------------------------------------------------------|
| `camunda_cpu_budget_broker_capacity_cpus`  | Effective CPUs available to the broker at startup (see below).                                |
| `camunda_cpu_budget_broker_usable_cpus`    | Capacity times `1 - reserved-fraction`.                                                       |
| `camunda_cpu_budget_broker_allocated_cpus` | Sum of each tenant's share times its number of local partition replicas, including followers. |
| `camunda_cpu_budget_broker_overcommitted`  | `1` if allocated exceeds usable, `0` otherwise.                                               |

The broker reports the JVM's `Runtime.availableProcessors()` capped by the container CPU quota
read from cgroup v2 (`cpu.max`) or cgroup v1 (`cpu.cfs_quota_us` / `cpu.cfs_period_us`). This keeps
a fractional limit such as `1.5` CPUs as `1.5` instead of the JVM's rounded-up `2`. The files are
usually readable from a non-root container; on non-Linux hosts, or when a rootless container does
not expose them, the broker falls back to `Runtime.availableProcessors()`.

Set `camunda.system.cpu-allocation.reserved-fraction` at the root, not per tenant. It defaults to
`0` and must be at least `0` and less than `1`. For example, on an 8-CPU broker, `0.15` leaves
6.8 CPUs for tenant budgets and 1.2 CPUs for work such as GC, Raft and messaging. This is a
planning allowance, not a separate pool of reserved threads.

## Check a proposed change

Query free capacity in cores **per broker**. A negative result is the shortfall:

```promql
camunda_cpu_budget_broker_usable_cpus - camunda_cpu_budget_broker_allocated_cpus
```

For example, if 6 CPUs are allocated out of 6.8 usable, adding two local replicas with a share
of 0.5 each would exceed capacity by 0.2 CPUs. Check `camunda_cpu_budget_limit_cpus` by
`physicalTenant` on the same target for individual active pool budgets. The broker total uses
replica assignments even while those pools are starting.

## Alert on overcommit

Use this Prometheus rule without aggregating across brokers. Spare capacity on one broker
does not compensate for a shortfall on another.

```yaml
groups:
  - name: zeebe-cpu
    rules:
      - alert: ZeebeBrokerCpuOvercommitted
        expr: camunda_cpu_budget_broker_overcommitted == 1
        annotations:
          summary: 'CPU budgets exceed usable capacity on {{ $labels.instance }}'
```

An overcommitted broker starts and enforces the configured budgets without scaling them down.
It recomputes the alert on startup and on replica assignment changes. Restarting with the same
capacity, shares and assignments raises the alert again. Move replicas, reduce shares or add CPU
capacity until the budgets fit. Apply static configuration changes with a rolling restart.

Separately, the broker warns when a tenant's local budget exceeds its actor pool's total CPU and
I/O worker count. For example, two workers cannot use three cores concurrently. Check pool sizing
and the tenant's share. The warning does not cap the budget or by itself trigger the broker alert.
