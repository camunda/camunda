---
name: physical-tenants-load-test
description: >-
  Size and measure a physical tenants load test (camunda-physical-tenants-load-test
  workflow, pt1..ptN tenants): broker memory per partition, PostgreSQL connections
  and PgBouncer, worker and offered-load sizing, and the broker counters to read
  instead of the starter. Use before or during a physical tenants / noisy neighbour
  run, when brokers crash-loop on RocksDB memory, when the RDBMS exporter cannot get
  a connection, or when the starter and the broker disagree on throughput.
---

# Physical tenants load test

Physical tenants runs fail in ways the daily tests never hit: brokers crash-loop on the RocksDB memory
budget, PostgreSQL runs out of connections, and an offered load below capacity produces no 503s to
observe. This skill covers what to size before deploying and what to measure afterwards.

Not here:

- Dispatching, updating, profiling and deleting a run → `load-test-ops` skill
- The per tenant interference report → `noisy-neighbour-report` skill
- Scenario definitions and scheduling → `load-tests/README.md`

## Broker memory

- The [physical-tenants workflow](../../../.github/workflows/camunda-physical-tenants-load-test.yml)
  sets both the request and limit via `broker-memory` (`12Gi` by default). Keep it the same across
  runs you compare.
- If RocksDB reports insufficient memory per partition or you're deploying manually, see
  [broker memory sizing](../../setup/README.md#broker-memory-for-physical-tenants).

## Size the PostgreSQL connections before deploying

Each broker opens one connection pool per physical tenant, so the connections to PostgreSQL grow with
`brokers × tenants`. 10 tenants on 3 brokers used 173–192 connections, which exhausts the default
`max_connections=100`. Symptoms: `CannotGetJdbcConnectionException` in the RDBMS exporter, flushes that
last 30 s (the pool wait), export queues that grow, and a broker stuck in startup.

- The `camunda-physical-tenants-load-test` workflow puts PgBouncer in front of PostgreSQL by default
  (`use-pgbouncer: true`), which avoids the problem. Keep it on for PostgreSQL runs.
- A local `make` deploy without the pooler needs `max_connections` raised before the load starts
  (300 for 10 tenants on 3 brokers):

  ```
  kubectl -n <ns> patch cluster.postgresql.cnpg.io postgresql --type merge \
    -p '{"spec":{"postgresql":{"parameters":{"max_connections":"300"}}}}'
  ```

## Size the workers and the offered load

Preview the workflow's tenant rates and worker counts without deploying. See the
[loadtestctl README](../../loadtestctl/README.md#physical-tenants) for the `physical-tenants profiles`
command.

- **Workers.** The daily stress tests run the chart default of 3 worker replicas (capacity 60, 10 threads,
  50 ms completion) for 650 PI/s with Elasticsearch, 700 PI/s without secondary storage, over gRPC and REST, and for
  550 PI/s with other storages. So one replica carries well over 100 PI/s, and the workflow default of 0.4 replicas per
  100 PI/s (1 replica for a 117 PI/s tenant) is right. In one run a 117 PI/s tenant on one replica logged
  `maximum capacity (maxJobsActive)` and its jobs timed out (152/s), but the exporters were stalled on the
  connection limit (above) at the time and slow completions fill `maxJobsActive`; the replicas and the
  connections were raised together, so a worker limit was never shown. When a worker logs that message,
  check the broker first (completion latency, backpressure, exporter lag) before adding replicas.
- **Capacity.** The offered load only shows interference between tenants when it is slightly above what the
  cluster can process. Measured on PostgreSQL over REST (10 tenants, 3 brokers with 4 CPU): 8.11 sustains
  about 340 PI/s without backpressure; at 423 offered it completed 313 PI/s, 8.10 completed 377. At 299 PI/s
  there were no 503s at all and so nothing to observe. The workflow does not use that value: for
  PostgreSQL, OpenSearch and Elasticsearch it takes the same uncalibrated estimate, 600 PI/s over gRPC and
  390 over REST (35% less). On PostgreSQL over REST 390 is above the measured 340, so the defaults (one
  saturating tenant at 3× and the quiet ones at 0.85×) overload it more than the intended 107%. Other
  storages need `cluster-capacity-rate`. Calibrate with a short run first.
- **Retries inflate the load.** The starters retry on 503, so at 423 PI/s offered the brokers saw about 550
  create requests/s. In an overload run the request rate is not the offered rate.

## Measure on the broker, not on the starter

The starter counts every HTTP 200 as a started instance and can disagree with the broker, especially while
the cluster is unhealthy. Use the broker counters per `physicalTenant` and compare at equal throughput:

- completed PIs: `zeebe_element_instance_events_total{type="PROCESS",action="completed"}`
- completed jobs: `zeebe_job_events_total{action="completed"}`, with `failed` and `timed out` next to it
- rejected requests: `http_server_requests_seconds_count{status="503"}`
- CPU per completed PI: `container_cpu_usage_seconds_total` of the brokers divided by the PI rate
- allocation: `jvm_gc_memory_allocated_bytes_total`. Do not infer allocation rates from profile sample counts.

Take the window after the exporters have caught up (`zeebe_log_appender_last_committed_position` against
`zeebe_exporter_last_exported_position`, and `zeebe_rdbms_exporter_flush_duration_seconds`), and compare
two versions only at the same offered load without backpressure: under overload the difference mixes the
cost of rejecting requests with the cost of processing.
