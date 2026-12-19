# Tracing

## Overview

The orchestration cluster uses [OpenTelemetry](https://opentelemetry.io/) for distributed tracing
(see [ADR-0012](../adr/orchestration-cluster/0012-distributed-tracing-with-opentelemetry.md)).
Metrics stay on Micrometer (see [metrics](./metrics.md)).

## Enabling tracing

By default the cluster traces nothing: it exports nothing and neither starts traces nor continues
those of callers (`management.opentelemetry.tracing.sampler=trace_id_ratio` with
`management.tracing.sampling.probability=0.0`). Continuing callers' traces is opt-in because clients
such as the OpenTelemetry Java agent sample every request by default, which would otherwise make
every command carry a trace context (about 55 bytes) in the log even when no OTLP endpoint is
configured. To collect traces:

1. Configure an OTLP endpoint via `OTEL_EXPORTER_OTLP_ENDPOINT` (or
   `management.opentelemetry.tracing.export.otlp.endpoint`).
2. Choose which requests to trace:
   - Continue the sampled traces of callers (for example via the OpenTelemetry Java agent, gRPC
     `withInterceptors(...)`, or REST `withChainHandlers(...)`) with
     `management.opentelemetry.tracing.sampler=parent_based_trace_id_ratio` (or
     `OTEL_TRACES_SAMPLER=parentbased_traceidratio`).
   - Head-sample requests on the cluster with `management.tracing.sampling.probability=0.01` (or
     `OTEL_TRACES_SAMPLER_ARG=0.01`). With the default `trace_id_ratio` sampler this also applies to
     requests that arrive with a trace context; with `parent_based_trace_id_ratio` it applies to
     requests without one.

Standard `OTEL_*` variables supported by Spring Boot (such as `OTEL_SDK_DISABLED`,
`OTEL_PROPAGATORS`, `OTEL_TRACES_SAMPLER`, and `OTEL_TRACES_SAMPLER_ARG`) map onto `management.*`
properties. OTLP log export is disabled by default (`management.logging.export.otlp.enabled=false`).

## Spans

|                         Span                         |   Kind   |                                                                                                                                         Created by                                                                                                                                          |
|------------------------------------------------------|----------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| HTTP request, e.g. `http post /v2/process-instances` | SERVER   | Spring MVC observation (REST gateway)                                                                                                                                                                                                                                                       |
| `{rpc.service}/{rpc.method}`                         | SERVER   | Micrometer `ObservationGrpcServerInterceptor` (gRPC gateway)                                                                                                                                                                                                                                |
| `camunda.broker_client <VALUE_TYPE> <INTENT>`        | CLIENT   | Broker client; one per partition attempt (`camunda.physical_tenant.id`, `camunda.partition.id`, `camunda.broker.id`, `camunda.value_type`, `camunda.intent`, `camunda.error.code`, `camunda.rejection.type`)                                                                                |
| `camunda.stream_processor <VALUE_TYPE> <INTENT>`     | SERVER   | Broker stream processor; from reading the command until the response is handed to transport (`camunda.physical_tenant.id`, `camunda.partition.id`, `camunda.value_type`, `camunda.intent`, `camunda.log.position`, `camunda.record.key`, `camunda.queue.wait_ms`, `camunda.rejection.type`) |
| `camunda.stream_processor.process`                   | INTERNAL | Stream processor; engine batch execution (`camunda.batch.commands`; `camunda.batch.attempt` only on retry)                                                                                                                                                                                  |
| `camunda.stream_processor.write`                     | INTERNAL | Stream processor; writing follow-up records with backpressure retries (`camunda.write.records`; `camunda.write.attempts` and `camunda.write.failure` only if a retry happened)                                                                                                              |
| `camunda.stream_processor.update_state`              | INTERNAL | Stream processor; committing the RocksDB state transaction                                                                                                                                                                                                                                  |
| `camunda.stream_processor.await_commit`              | INTERNAL | Stream processor; waiting until the Raft commit of the written records is observed on the stream processor actor                                                                                                                                                                            |

Reading a trace:

- **Commit to response**: `camunda.stream_processor.await_commit` ends when the commit is observed,
  not when the response is sent. The time between that and the response being handed to the
  transport (waiting behind earlier side effects on the same actor) stays inside the
  `camunda.stream_processor` `SERVER` span without a child span.
- **Gateway overhead**: time inside the gateway `SERVER` span outside the broker client `CLIENT`
  span (authentication, request/response mapping).
- **Backpressure & command API rejections**: `RequestRetryHandler` keeps partition retries under the
  same gateway span. Each rejected attempt shows `camunda.physical_tenant.id`, `camunda.partition.id`,
  `camunda.broker.id`, `camunda.error.code`, and the exact rejection reason (write limit vs. request
  limit vs. disk space) in the `CLIENT` span status description.
- **Network + log backlog**: gap between the start of the `CLIENT` span and the start of the broker
  `SERVER` span; `camunda.queue.wait_ms` separates broker log queueing from network latency (computed
  from the command's append timestamp, so values across a leader failover can include clock skew).
- **Rejections**: business rejections are recorded as `camunda.rejection.type` without setting error
  status. Exception: when a processor raises the rejection as an exception and turns it into a
  rejection in its error handling (for example an invalid resource in a deployment), the broker
  `camunda.stream_processor` span and its `camunda.stream_processor.process` child also have error
  status and an `exception` event, which keeps the stack trace. Unexpected processing errors are
  returned as rejections too, with `camunda.rejection.type` set to `PROCESSING_ERROR` or
  `EXCEEDED_BATCH_RECORD_SIZE`; the gateway reports these two types as internal errors. To count only
  unexpected broker errors:
  - In error-rate queries on `camunda.stream_processor` spans, exclude spans whose
    `camunda.rejection.type` has any other value.
  - The `camunda.stream_processor.process` child doesn't carry `camunda.rejection.type`. Queries and
    tail-sampling rules that match error status on any span of a trace must check the attribute on
    the parent `camunda.stream_processor` span instead.

### Backups

|                Span                |   Kind   |                                                                                                                                                                 What it measures                                                                                                                                                                 |
|------------------------------------|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `camunda.backup.log_upload`        | INTERNAL | One non-empty log upload batch, from checking the history manifest through segment replication and progress updates. `camunda.backup.first_index` is the first attempted index; `camunda.backup.last_index` advances after each confirmed segment and is absent if none was confirmed.                                                           |
| `objectstore.<operation>`          | CLIENT   | One streaming object request. `object_store.key` or `object_store.prefix` identifies the target. Writes include `object_store.bytes` even on failure when the size is known. `objectstore.await_replication` reports the key count and the first key as a sample.                                                                                |
| `camunda.backup.store.<operation>` | CLIENT   | One asynchronous backup store call through completion. Manifest operations include `save`, `save_in_progress`, `complete_in_progress`, `await_manifest_replication`, `get_status`, `list`, `mark_failed`, `mark_failed_if_in_progress`, `mark_deleted` and `delete`. Metadata operations are `store_backup_metadata` and `load_backup_metadata`. |

Match spans to metrics using `camunda.physical_tenant.id`, `camunda.partition.id` (when known)
and, on streaming requests, `camunda.backup.component`. Single-backup manifest operations also
carry `camunda.backup.id`. Check the store span's exception event for the original failure, such
as a denied manifest write, even when streaming transfers succeeded.

The upload span includes time waiting for transfer permits. Its child request spans start **after**
admission. Gaps between children can include journal reads and compression as well as permit wait.
Compare in-flight transfers with `zeebe.backup.object.store.inflight.limit` for the same broker and
tenant. Exclude `await_replication`, which does not take a permit; legacy file transfers share the
budget but are not counted by streaming request meters.

Idle ticks do not start upload spans. Store-tail discovery before the uploader knows whether work
remains can produce independent requests. To sample background batches and their children together,
use `parent_based_trace_id_ratio` with a nonzero probability; caller-only sampling misses new roots.

## Known gaps

- `traceContext` is not yet forwarded onto follow-up records, so follow-up commands processed in
  later batches, timers, and inter-partition commands are not traced.
- For requests whose response is sent by a later batch (such as `CreateProcessInstanceWithResult`),
  the broker span ends after the creation batch commits with the event `camunda.response_deferred`.
- On leader step-down or stream processor failure while processing/committing, in-flight broker
  spans end with error status and the event `camunda.leader_changed` or `camunda.processing_aborted`. If
  the command was already committed before step-down, the new leader continues the trace when it
  processes it.
- Only requests built on `BrokerExecuteCommand` carry `traceContext` across the transport.
  `ActivateJobs` long polling (which runs in gateway actors) is not connected yet.

## Adding instrumentation

Inject `OpenTelemetry` (via `ObjectProvider<OpenTelemetry>` in Spring beans with
`getIfAvailable(OpenTelemetry::noop)`, defaulting to `OpenTelemetry.noop()` outside Spring) and
obtain a `Tracer` from it. Because the actor scheduler does not propagate thread-local context,
capture `Context.current()` explicitly on the calling thread only when
`Span.current().getSpanContext().isSampled()` is true, and never retain contexts in long-lived
state.
