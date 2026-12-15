# Reliability review guidelines: clients, gateway and configuration

> **Audience:** engineers changing the Java client, the gateway or configuration defaults, and
> the `reliability-review` skill that reviews those changes.

These rules describe how client, gateway and configuration code should behave when something
goes wrong: a dependency is slow, an instance restarts, the cluster is overloaded. Each rule says
what to look for in a change, the failure it prevents, and when it does not apply.

Source review finds code-level signals early. It cannot tell how severe a problem is in a real
deployment, or whether a fix fully works. Load tests and Chaos Days establish that (see
[reliability testing](testing/reliability-testing.md)). A finding under these rules is a
hypothesis worth a test, not a measured result.

## Table of contents

1. [Scope](#1-scope)
2. [How to apply these rules](#2-how-to-apply-these-rules)
3. [Failure scenarios](#3-failure-scenarios)
4. [Timeouts and deadlines](#4-timeouts-and-deadlines)
5. [Retries, backoff and reconnects](#5-retries-backoff-and-reconnects)
6. [Overload and work amplification](#6-overload-and-work-amplification)
7. [Threads, capacity and shared resources](#7-threads-capacity-and-shared-resources)
8. [Connection and stream lifecycle](#8-connection-and-stream-lifecycle)
9. [Configuration defaults](#9-configuration-defaults)
10. [Observability of failures](#10-observability-of-failures)
11. [Sources](#11-sources)

## 1. Scope

The rules apply to changes in:

- the Java client: `clients/java/`
- the gateway: `zeebe/gateway/`, `zeebe/gateway-grpc/`, `zeebe/gateway-rest/`, and the HTTP
  mapping they share, `gateways/gateway-mapping-http/` — the REST error path ends there, in
  `GatewayErrorMapper`, so a review that stopped at the module boundary could not see how a
  failure is mapped or logged
- configuration and its defaults: `configuration/`, `dist/src/main/config/defaults.yaml`, client
  defaults set by the Spring Boot starters in `clients/`, and the broker's own config classes in
  `zeebe/broker/src/main/java/io/camunda/zeebe/broker/system/configuration/` — backpressure
  settings live there and decide what a client sees as overload, and rule 9.2 compares a setting
  with its counterpart, which it cannot do when only one side can trigger a review

Out of scope for now: broker internals other than those config classes, the engine, exporters,
the webapps and the MCP gateway `gateways/gateway-mcp/`.

## 2. How to apply these rules

- **A finding needs a trigger in the change**: a changed line, or a changed effective default.
  Unchanged code may be cited to explain the impact, but a problem that the change neither
  introduces nor makes worse is out of scope.
- **Walk the change through the scenarios in [section 3](#3-failure-scenarios)** that are
  relevant to it, and cite the code for every step: "this call has no deadline (line X), so in a
  network partition the caller waits until ...". A step without code behind it is a guess.
- **Check "Does not apply when"** before reporting. Some rules pull in opposite directions; that
  part says which one wins.
- **Report nothing** when the change does not support a finding.
- **Say what would confirm the finding**: a unit test, a load test or a chaos experiment. Source
  review cannot measure impact.

## 3. Failure scenarios

Use these scenarios, and only these, when walking through a change. They keep reviews comparable
and make clear what was checked.

Each scenario has a label (S for scenario) that the rules and the review findings use to refer to
it: "in scenario S3" means "in a network partition".

- **S1 Rolling restart:** gateways or brokers stop and are replaced one at a time. Their
  connections close, requests in flight fail, and addresses may change.
- **S2 Slow dependency:** a broker, gateway or secondary storage responds, but much later than
  usual. Nothing fails outright.
- **S3 Network partition:** packets to an address are dropped, so connects and requests hang
  instead of failing fast.
- **S4 Overload:** the cluster rejects requests (backpressure, resource exhausted) because it
  cannot keep up.
- **S5 Recovery after an outage:** a dependency comes back after minutes of downtime, and every
  client and queued item resumes at once.
- **S6 Many clients or connections:** the number of workers, clients or connections grows well
  beyond what tests use.
- **S7 Long uptime:** the process runs for days or weeks, through many reconnects and restarts of
  its dependencies.

## 4. Timeouts and deadlines

### 4.1 Bound every remote call in time

Every call that crosses the network has a limit on how long it may take: to connect, to get a
response, and overall.

- **Look for:** HTTP, gRPC or database clients built without a connect or request timeout;
  timeouts set to zero, infinite or "disabled" by default; blocking calls on futures or responses
  without a timeout; new remote calls without a deadline.
- **Failure scenario:** in scenario S3, a call without a limit can wait for minutes. Whatever
  waits on it (a thread, a connection, a lock) is stuck for that long.
- **Does not apply when:** the call is deliberately long-lived, such as a stream or a long poll,
  and the client can itself see that it is still alive (keepalive, heartbeat). Section 8 covers
  those. A server-side limit alone does not count: the client never observes it, so if the
  connection or the response is lost the client waits anyway. Opening the connection, and
  noticing that an open one has stalled, still need bounds of their own.
  Also when the call blocks a thread that serves other work: rule 7.1 covers it and wins, because
  the thread is held whether or not the call is bounded, so a bound alone would not fix it. A call
  only started on such a thread, completing elsewhere, holds nothing: 7.1 does not reach it, so it
  still needs a deadline under this rule.
- **Sources:** AWS Builders' Library, *Timeouts, retries, and backoff with jitter*; *Release It!*,
  Timeouts pattern and Integration Points anti-pattern.

### 4.2 Make timeouts fit together

Timeouts along one call path are consistent with each other: an inner timeout, multiplied by the
number of attempts and plus the backoff between them, fits within the outer deadline. The callee
stops working on a request once the caller's deadline has passed, so that no capacity is spent
producing an answer nobody is waiting for.

- **Look for:** a new or changed timeout without a look at the timeouts around it; retries inside
  a call that has its own deadline; a client request timeout shorter than the server's processing
  limit, or much longer than it; per-attempt timeouts that do not shrink with the remaining
  deadline.
- **Failure scenario:** in scenario S2, the outer deadline expires while inner retries are still
  running. The caller gives up, but the work continues and keeps adding load, or the caller
  retries again on top of it.
- **Does not apply when:** the inner operation is cancelled when the outer deadline expires, and
  that cancellation reaches the server.
- **Sources:** gRPC, *Deadlines* guide; AWS Builders' Library, *Timeouts, retries, and backoff
  with jitter*.

## 5. Retries, backoff and reconnects

### 5.1 Back off exponentially, with a cap and jitter

Retries and reconnect attempts wait longer after each failure, up to a maximum, with randomness
added so that clients do not retry in step.

- **Look for:** fixed retry delays; retry or reconnect loops without any delay; exponential
  backoff without jitter; backoff that is never reset after a success, or reset too early.
- **Failure scenario:** in scenario S5, a dependency comes back and every client retries at the
  same moment, overloading it again. With fixed delays, the clients stay in step after every
  attempt.
- **Does not apply when:** the operation is triggered by a user or caller who gets the error
  back, and nothing retries automatically.
- **Sources:** AWS Architecture Blog, *Exponential backoff and jitter*; gRPC, *Connection backoff
  protocol*.

### 5.2 Retry only what can succeed, and only a bounded number of times

Errors are sorted into kinds, and each kind is handled on purpose: a transient failure may be
retried, a permanent one is reported, an overload signal is handled under rule 5.3. Retries stop
after a limit.

- **Look for:** a catch-all that retries every exception; retries of validation or permission
  errors; retry loops without a maximum number of attempts or total time; error handling that
  treats different causes the same way when they need different responses.
- **Failure scenario:** a request that can never succeed is retried forever, using threads and
  connections and adding load, while the caller never learns why it failed.
- **Does not apply when:** the retry is the explicit, documented contract of the operation, for
  example a background loop that must keep trying, and it follows rules 5.1 and 5.3.
- **Sources:** AWS Builders' Library, *Timeouts, retries, and backoff with jitter*; gRPC proposal
  A6, *Client retries*.

### 5.3 Do not retry into overload

When the system signals that it is overloaded, clients and the gateway reduce the load they send
instead of sending the same requests again. Retries happen in one layer only.

- **Look for:** retries on backpressure or resource-exhausted responses without backoff; a retry
  in a layer that calls another layer which also retries; no retry budget or token bucket for
  automatic retries.
- **Failure scenario:** in scenario S4, every rejected request comes back again at once. Retries
  in two layers multiply: three attempts in each of two layers send up to nine requests for one
  call. The overload lasts longer, or never ends.
- **Does not apply when:** the retry goes to a different, healthy target, and the overload signal
  is specific to the first one.
- **Sources:** Google SRE book, *Addressing cascading failures* and *Handling overload*; AWS
  Builders' Library, *Timeouts, retries, and backoff with jitter*.

### 5.4 Retry only idempotent or deduplicated work

An operation that may be retried, or delivered twice, gives the same result when it runs twice.

- **Look for:** automatic retries of commands that create or change state without a request ID
  or other deduplication; retries after a timeout, where the first attempt may still have
  succeeded.
- **Failure scenario:** a request times out on the client but succeeds on the server. The retry
  runs it a second time and creates a duplicate.
- **Does not apply when:** the server rejects the second attempt as a duplicate, or the operation
  is idempotent by design.
- **Sources:** AWS Builders' Library, *Making retries safe with idempotent APIs*.

### 5.5 Spread out work that would otherwise happen in step

Work that many clients, connections or instances start at the same time, because of a shared
timer, a restart or one shared event, is spread out with jitter.

- **Look for:** fixed-interval timers that start at the same moment on every instance; caches,
  tokens or connections that all expire after the same fixed duration; many components reacting
  to one event at the same moment.
- **Failure scenario:** in scenario S6, thousands of clients refresh, reconnect or poll in the
  same second. The load arrives in spikes, and latency rises for everyone during each spike.
- **Does not apply when:** the number of participants is small and fixed, such as a handful of
  brokers.
- **Sources:** AWS Architecture Blog, *Exponential backoff and jitter*; AWS Builders' Library,
  *Timeouts, retries, and backoff with jitter*.

## 6. Overload and work amplification

### 6.1 Bound queues and buffers

Every queue, buffer and in-memory backlog has a limit, and it is clear what happens when the limit
is reached: reject, drop, or block the producer.

- **Look for:** unbounded queues, lists or maps that grow with load; executors with unbounded work
  queues; buffering of responses or requests without a size limit.
- **Failure scenario:** in scenarios S2 or S4, the queue keeps growing. Memory runs out, or items
  wait so long that they time out before they are processed and all the work done on them is
  wasted.
- **Does not apply when:** the size is bounded by something else that is enforced, such as a
  fixed number of partitions or a limit on in-flight requests.
- **Sources:** AWS Builders' Library, *Avoiding insurmountable queue backlogs*; *Release It!*,
  Back Pressure pattern.

### 6.2 Do not do more work per request when the system is unhealthy

Failure handling does not multiply the load: rejecting, failing or retrying an item costs less
than processing it, not more.

- **Look for:** failure handling that makes additional remote calls or fans out; fallbacks that
  call another, more expensive path; error handling whose cost grows with the number of failures.
- **Failure scenario:** in scenario S4, every rejection triggers more requests to the cluster that
  is already overloaded. The extra load keeps it overloaded after the original cause is gone,
  which is how a short spike becomes a long outage.
- **Does not apply when:** the extra work is constant per failure and much cheaper than the
  original request, and it is needed for correctness.
- **Sources:** Google SRE book, *Addressing cascading failures*; Bronson et al., *Metastable
  failures in distributed systems*; AWS Builders' Library, *Avoiding fallback in distributed
  systems*.

### 6.3 Reject early, cheaply and with a reason

When work must be refused, it is refused before expensive processing starts, with a response that
tells the caller it is an overload condition.

- **Look for:** limits checked after the work is done; overload reported as a generic error;
  rejections that are hard to tell apart from bugs.
- **Failure scenario:** in scenario S4, the cluster spends its capacity on requests it rejects at
  the end, and clients cannot tell that they should back off.
- **Does not apply when:** the check needs the result of the work, and the work is cheap.
- **Sources:** AWS Builders' Library, *Using load shedding to avoid overload*; Google SRE book,
  *Handling overload*.

### 6.4 Plan for the backlog after recovery

When a dependency comes back, the work that piled up does not all arrive at once, and new work is
not stuck behind old work that has already timed out.

- **Look for:** catch-up loops that process a backlog without a rate limit; old items processed
  before new ones when the old ones are probably expired; no way to drop work that is no longer
  useful.
- **Failure scenario:** in scenario S5, the backlog overloads the dependency again right after it
  recovers, and the system never gets back to normal.
- **Does not apply when:** the backlog is small and bounded by rule 6.1.
- **Sources:** AWS Builders' Library, *Avoiding insurmountable queue backlogs*; Huang et al.,
  *Metastable failures in the wild*.

## 7. Threads, capacity and shared resources

### 7.1 Do not block shared threads

Threads that serve many tasks (event loops, gRPC and Netty callback threads, shared schedulers,
single-thread executors) never sleep, wait on I/O or wait to acquire a resource.

- **Look for:** `Thread.sleep`, blocking `get()` or `join()`, synchronous remote calls or blocking
  queue operations inside callbacks, scheduled tasks or code that runs on a shared executor.
- **Failure scenario:** in scenario S2, one slow task blocks the shared thread, and every other
  task on it stops too, including unrelated ones.
- **Does not apply when:** the thread is dedicated to that one task, and blocking it affects
  nothing else. When a call is both unbounded in time and on a shared thread, this rule wins over
  4.1 and the finding is reported here, once.
- **Sources:** *Release It!*, Blocked Threads anti-pattern.

### 7.2 Release capacity on every path

Permits, counters and other capacity limits that are taken for a unit of work are given back on
every way that work ends: success, failure, rejection, exception, timeout and cancellation.

- **Look for:** an acquire without a matching release in `finally`; counters increased in one
  place and decreased only on the success path; catch blocks that swallow an exception without
  undoing what was taken.
- **Failure scenario:** under scenarios S1 or S4, the error paths run far more often than in
  tests. Each one leaks a bit of capacity, until the component believes it is full and stops
  taking work.
- **Does not apply when:** the capacity is owned by a resource that is closed as a whole on
  failure, and closing it releases everything.
- **Sources:** Java SE `Semaphore` documentation (release in `finally`); *Release It!*, Steady
  State pattern.

### 7.3 Keep one slow item or path from holding up others

Work that is independent is not processed in a way that makes it wait for the slowest item, and
when several paths share one limit, none of them can be starved.

- **Look for:** independent items or sources processed in sequence, where one of them can block;
  a shared limit with no guarantee that every user of it eventually gets a share.
- **Failure scenario:** in scenario S2, the first slow item delays every item behind it. Items
  that were ready are delayed until they time out, or one path never gets capacity.
- **Does not apply when:** the items must be processed in order, and that ordering is documented.
- **Sources:** *Release It!*, Blocked Threads anti-pattern; Dean and Barroso, *The tail at scale*.

## 8. Connection and stream lifecycle

### 8.1 Recover from every way a connection or stream can end

Long-lived connections, streams and long polls can end for many reasons: the server closes them,
an idle or age limit is reached, a keepalive fails, the instance is replaced. The client handles
each one and recovers without a restart, and no error leaves it in a state from which it stops
trying.

- **Look for:** a new way for a connection or stream to end without a matching recovery path;
  recovery that depends on a callback that some ends do not trigger; states the component can
  enter but never leave on its own.
- **Failure scenario:** in scenarios S1 or S7, a stream ends in a way the code did not expect. The
  component stays connected but idle, or stops working altogether, until someone restarts it.
- **Does not apply when:** the end is final by design, such as an explicit close by the user.
- **Sources:** gRPC proposal A9, *Server-side connection management*; gRPC, *Keepalive* guide.

### 8.2 Expect endpoints to change during restarts

During a rolling restart, the addresses behind a service change. A client that resolved them
earlier may try addresses where nothing is listening anymore.

- **Look for:** addresses resolved once and kept; no re-resolution after connection failures.
- **Failure scenario:** in scenario S1, the client keeps trying addresses of instances that no
  longer exist, and requests fail or wait until it reaches one that is running.
- **Does not apply when:** the client connects through a stable virtual address, and something
  else routes only to running instances.
- **Sources:** Kubernetes documentation, *Pod lifecycle* (termination) and *Service* (headless
  Services).

### 8.3 Schedule periodic work exactly once

Restarts, reconnects and recoveries do not schedule the same periodic task again while an earlier
instance of it is still scheduled.

- **Look for:** `schedule` calls in a start, resume or recover path without cancelling or checking
  the previous task; listeners registered again on every reconnect.
- **Failure scenario:** in scenario S7, each recovery adds another copy of the task. After many
  recoveries the work runs many times as often as intended.
- **Does not apply when:** the task is idempotent and cheap, and running it more often is
  harmless.
- **Sources:** *Release It!*, Steady State pattern.

### 8.4 Shut down in order

On shutdown, a component stops accepting new work first, then finishes or hands back the work in
flight, then closes its connections.

- **Look for:** connections closed before in-flight requests complete; no drain period; work in
  flight that is neither completed nor returned when the component stops.
- **Failure scenario:** in scenario S1, every restart fails the requests in flight, and work that
  was taken but not finished waits for a timeout before anyone else can take it.
- **Does not apply when:** the in-flight work is safe to drop and is retried elsewhere at once.
- **Sources:** Kubernetes documentation, *Pod lifecycle* (termination of pods).

## 9. Configuration defaults

### 9.1 Treat a changed default as a behavior change

A new or changed default changes the behavior of every installation that does not set the value.
Its effect on all components that depend on it is reviewed like a code change.

- **Look for:** a changed default value in `defaults.yaml`, a configuration class or a client
  builder, without a description of who is affected; a changed default for a timeout, interval or
  limit; an option that was off by default being turned on.
- **Failure scenario:** a default that is right for one problem changes the behavior of clients
  and long-running calls that nobody checked, and the regression appears only under real load.
- **Does not apply when:** the default only affects the component it is defined in, and its
  effect is covered by tests.
- **Sources:** Google SRE book, *Addressing cascading failures* (changes to limits and settings);
  AWS Builders' Library, *Timeouts, retries, and backoff with jitter*.

### 9.2 Keep settings on both sides compatible

Settings that the client and the server both have (keepalive intervals, timeouts, message size
limits, connection limits) work together.

- **Look for:** a client setting changed without checking the server's matching setting, or the
  other way around; keepalive pings more frequent than the server permits; client timeouts that
  do not match server limits.
- **Failure scenario:** the server closes connections it considers misbehaving, or the client
  gives up on requests the server is still processing.
- **Does not apply when:** the setting is local and the other side has no counterpart.
- **Sources:** gRPC, *Keepalive* guide; gRPC proposal A9, *Server-side connection management*.

### 9.3 Validate configured values at the edges

Durations, sizes and counts are checked for zero, negative and very large values, and for values
that overflow when added to a timestamp or multiplied.

- **Look for:** durations converted to deadlines without a bound; `Duration.ZERO` or a maximum
  value with an undocumented meaning; sizes and counts used without a range check.
- **Failure scenario:** a value meant as "no limit" overflows into a deadline in the past, and
  every call fails at once. A value of zero turns a limit off, or blocks everything.
- **Does not apply when:** the configuration layer already validates the value, and the check is
  covered by a test.
- **Sources:** Java SE `java.time.Duration` documentation.

## 10. Observability of failures

### 10.1 Count rejections and errors where they happen

Error and rejection paths update the same metrics as the success path, so that an operator can
tell overload apart from failure and from idleness.

- **Look for:** early returns or rejections that skip the metrics the normal path records; errors
  counted under a generic label; a new failure path without a metric.
- **Failure scenario:** in scenario S4, the metrics show no load and no errors while every request
  is rejected, and operators look in the wrong place.
- **Does not apply when:** a metric for that path already exists elsewhere and is documented.
- **Sources:** Google SRE book, *Monitoring distributed systems*.

### 10.2 Rate-limit logs on paths that run for every failure

Logging on a path that runs once per failed or rejected item is rate limited or aggregated.

- **Look for:** `warn` or `error` logs in a per-item failure or rejection path; stack traces
  logged for expected conditions. In the broker and gateway, prefer the existing
  `ThrottledLogger`, held per instance.
- **Failure scenario:** in scenario S4, logging floods the output, costs CPU and I/O when the
  system has least to spare, and hides the first message that explained the cause.
- **Does not apply when:** the path runs at most a few times, such as during startup.
- **Sources:** Google SRE book, *Monitoring distributed systems*; *Release It!*, Steady State
  pattern.

## 11. Sources

- AWS Builders' Library:
  [Timeouts, retries, and backoff with jitter](https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/),
  [Avoiding insurmountable queue backlogs](https://aws.amazon.com/builders-library/avoiding-insurmountable-queue-backlogs/),
  [Using load shedding to avoid overload](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload/),
  [Avoiding fallback in distributed systems](https://aws.amazon.com/builders-library/avoiding-fallback-in-distributed-systems/),
  [Making retries safe with idempotent APIs](https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/)
- AWS Architecture Blog:
  [Exponential backoff and jitter](https://aws.amazon.com/blogs/architecture/exponential-backoff-and-jitter/)
- Google SRE book:
  [Handling overload](https://sre.google/sre-book/handling-overload/),
  [Addressing cascading failures](https://sre.google/sre-book/addressing-cascading-failures/),
  [Monitoring distributed systems](https://sre.google/sre-book/monitoring-distributed-systems/)
- Michael Nygard,
  [Release It!, second edition](https://pragprog.com/titles/mnee2/release-it-second-edition/):
  stability anti-patterns and patterns
- Bronson et al.,
  [Metastable failures in distributed systems](https://sigops.org/s/conferences/hotos/2021/papers/hotos21-s11-bronson.pdf)
  (HotOS 2021)
- Huang et al.,
  [Metastable failures in the wild](https://www.usenix.org/conference/osdi22/presentation/huang-lexiang)
  (OSDI 2022)
- Dean and Barroso, [The tail at scale](https://research.google/pubs/the-tail-at-scale/)
- gRPC: [Connection backoff protocol](https://github.com/grpc/grpc/blob/master/doc/connection-backoff.md),
  [Keepalive](https://grpc.io/docs/guides/keepalive/),
  [Deadlines](https://grpc.io/docs/guides/deadlines/),
  [A6 Client retries](https://github.com/grpc/proposal/blob/master/A6-client-retries.md),
  [A9 Server-side connection management](https://github.com/grpc/proposal/blob/master/A9-server-side-conn-mgt.md)
- Kubernetes: [Pod lifecycle](https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/),
  [Service](https://kubernetes.io/docs/concepts/services-networking/service/)
- Java SE:
  [`Semaphore`](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Semaphore.html),
  [`Duration`](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/time/Duration.html)
- Camunda: [Backpressure](zeebe/backpressure.md), [Reliability testing](testing/reliability-testing.md)

