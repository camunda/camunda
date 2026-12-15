# Metrics behind the noisy neighbour report

`W` is the window (default 15 minutes), evaluated at the end of the window. `tenant` is derived from the
pod name with `label_replace`: `starter-(pt[0-9]+)-.*` gives `pt<N>`, anything else is `default`. The
same is done for `worker-...` pods.

## Per tenant, from the load testers

Defined in `load-tests/load-tester/.../metrics/StarterMetricsDoc.java` and
`StarterLatencyMetricsDoc.java`.

|                  Number                  |                                                                     Metric                                                                      |                                                                               Notes                                                                               |
|------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Offered load (PI/s)                      | `rate(starter_process_instances_submissions_total[W])`                                                                                          | `submitted` + `skipped`. Falls back to answered requests when missing                                                                                             |
| Skipped                                  | the `skipped` outcome of the same counter                                                                                                       | The starter dropped the request because too many were in flight: the generator or the cluster is too slow                                                         |
| Served (PI/s)                            | `rate(starter_process_instances_started_total{outcome="success"}[W])`                                                                           |                                                                                                                                                                   |
| Rejected                                 | `outcome="failure"` of the same counter                                                                                                         | Backpressure has `error` `grpc_resource_exhausted`, `http_503` or `http_429`                                                                                      |
| Response latency p50 / p90 / p99 / p99.9 | `histogram_quantile(q, sum by (tenant, le) (increase(starter_response_latency_seconds_bucket[W])))`                                             | From sending the request until it returns, including failed requests. p90 is in JSON                                                                              |
| Data visibility p50 / p90 / p99 / p99.9  | Same query with `starter_data_availability_latency_seconds_bucket`                                                                              | From sending the create request until the instance can be queried. The starter also records entries removed after its 90 s timeout                                |
| Estimated observations and overflow      | For the same per-tenant bucket increases, `+Inf` is the total, and `1 - last finite bucket / total` is the fraction above the last finite bound | A quantile above that bound is shown as `>bound` instead of Prometheus's clipped estimate. JSON omits its numeric estimate and keeps the bound and overflow share |
| Observed max                             | `max by (tenant) (max_over_time(starter_response_latency_seconds_max[W]))`, and the equivalent `starter_data_availability_latency_seconds_max`  | Largest scraped Micrometer rolling max. It is not derived from buckets and need not equal the true maximum of requests inside `W`                                 |
| Waiting for storage                      | `avg_over_time(starter_data_availability_pending_process_instances[W])`                                                                         | Instances started but not yet queryable                                                                                                                           |
| In flight                                | `avg_over_time(starter_process_instances_in_flight[W])`                                                                                         | Requests without an answer                                                                                                                                        |
| Jobs handled (/s)                        | `rate(camunda_client_worker_job_handled_total[W])`                                                                                              | Worker client metric. Verify that it is scraped                                                                                                                   |

Each p99 target checks whether at least 99% of observations fall in the bucket ending exactly at
its configured bound. Without samples or an exact bucket, the result is unmeasured and does not
pass. With `--skip-storage-visibility`, data visibility is explicitly not applicable in both runs;
the export check still applies. Use windows with one histogram bucket layout per metric so the
counts are comparable across the tenant's pods.

## Per tenant, from the brokers

The metrics carry `physicalTenant` and `partition` (`PartitionKeyNames`). The partition number is unique
only within one tenant.

|          Number           |                                                                                                                                                                                                                                  Query                                                                                                                                                                                                                                  |
|---------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Export queue (records)    | `sum by (physicalTenant) (max by (physicalTenant, partition) (zeebe_log_appender_last_committed_position) - min by (physicalTenant, partition) (zeebe_exporter_last_exported_position))`                                                                                                                                                                                                                                                                                |
| Change of the queue       | the same expression at the end minus at the start of the window                                                                                                                                                                                                                                                                                                                                                                                                         |
| Highest queue             | `max_over_time((<expression>)[W:1m])`                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| Export rate (fallback)    | `sum by (physicalTenant) (delta(zeebe_exporter_last_exported_position[W]) / <window seconds>)`                                                                                                                                                                                                                                                                                                                                                                          |
| Queue per partition       | `max by (physicalTenant, partition) (zeebe_log_appender_last_committed_position) - min by (physicalTenant, partition) (zeebe_exporter_last_exported_position)`. `min` takes the slowest exporter of the partition                                                                                                                                                                                                                                                       |
| Export rate per partition | `min by (physicalTenant, partition) (sum by (physicalTenant, partition, exporter) (delta(zeebe_exporter_last_exported_position[W]) / <window seconds>))`. Use `delta` because position is a gauge. Sum across brokers first to combine partial rates when leadership moves, then take the slowest exporter                                                                                                                                                              |
| Export throughput         | the rate per partition above, summed over the partitions of a tenant, and its share of the sum over the tenants. Positions per second, not exact records. Every tenant has its own partitions, so the positions of different tenants are separate logs                                                                                                                                                                                                                  |
| Export lag (s)            | Queue divided by rate for each partition. The tenant's lag is its worst partition: a summed queue over a summed rate lets the fast partitions hide a slow one. Use the summed queue over the summed rate only when there are no partition metrics. A positive queue with a rate of 0 is a confirmed stall (`stalled`), even if another partition is missing data. Otherwise, a missing queue or rate for any observed partition makes the target unmeasured, not a pass |

To check that the label exists on a namespace: `count by (physicalTenant) (zeebe_exporter_last_exported_position{namespace="<ns>"})`.

## Cluster context

|              Number              |                                                Query                                                 |
|----------------------------------|------------------------------------------------------------------------------------------------------|
| Requests dropped by backpressure | `sum(rate(zeebe_dropped_request_count_total[W])) / sum(rate(zeebe_received_request_count_total[W]))` |
| CPU per broker                   | `sum by (pod) (rate(container_cpu_usage_seconds_total{pod=~"camunda-[0-9]+"}[W]))`                   |
| CPU throttling per broker        | `rate(container_cpu_cfs_throttled_periods_total) / rate(container_cpu_cfs_periods_total)`            |

## Statistics

- **Served share** = served divided by offered. A tenant is served when it is at least `--min-service`.
- **Spread** = mean, min, max, population standard deviation and CV (standard deviation / mean), over the
  quiet tenants.
- **Jain's fairness index** = `(sum x)^2 / (n * sum x^2)` over the quiet tenants' served share. 1 is even,
  `1/n` is one tenant getting everything.
- **Interference** = value of a quiet tenant in the noisy run divided by the value of the same tenant in the
  reference run. Noisy tenants are not compared.
- **Fair share** = the tenant's weight divided by the sum of weights. Tenants without a load tester are left out.

## Other useful numbers not in the report

- Tenant CPU in cores: `rate(camunda_cpu_budget_used_seconds_total[5m])` with fixed CPU allocation.
  See [broker capacity and overcommit alerts](../../zeebe/docs/broker-cpu-capacity.md).
- Processing queue per tenant: `max by (physicalTenant, partition) (zeebe_log_appender_last_appended_position) - max by (physicalTenant, partition) (zeebe_stream_processor_last_processed_position)`.

See the [loadtestctl README](../loadtestctl/README.md#physical-tenants) for how to run the report.
