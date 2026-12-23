# Reliability review guidelines

> **Audience:** engineers who write or review code that calls other services, runs on shared
> threads or ships defaults.

These rules describe how code should behave when something goes wrong: a dependency is slow, an
instance restarts, the cluster is overloaded. Each rule says what to look for in a change, the
failure it prevents, and when it does not apply.

Source review finds code-level signals early. It cannot tell how severe a problem is in a real
deployment, or whether a fix fully works. Load tests and Chaos Days establish that (see
[reliability testing](testing/reliability-testing.md)). A finding under these rules is a
hypothesis worth a test, not a measured result.

## Table of contents

- [1. Scope](#1-scope)
- [2. How to read a rule](#2-how-to-read-a-rule)
- [3. Failure scenarios](#3-failure-scenarios)
- [4. Timeouts and deadlines](#4-timeouts-and-deadlines)
- [5. Threads, capacity and shared resources](#5-threads-capacity-and-shared-resources)
- [6. Connection and stream lifecycle](#6-connection-and-stream-lifecycle)
- [7. Configuration defaults](#7-configuration-defaults)
- [8. Observability of failures](#8-observability-of-failures)
- [9. Retries, backoff and reconnects](#9-retries-backoff-and-reconnects)
- [10. Overload and work amplification](#10-overload-and-work-amplification)
- [Sources](#sources)

## 1. Scope

The rules are general: they apply to any code that calls over the network, runs on shared threads
or ships defaults, including the communication between brokers and gateways. The files the
`reliability-review` skill reviews are narrower on purpose; see its Scope section.

## 2. How to read a rule

Every rule has the same parts, in the same order: the rule itself, **Look for**, **Failure
scenario**, **Does not apply when** and **Sources**. When two rules fit the same code, the "Does
not apply when" of one may say which applies. The steps of a review are in the `reliability-review`
skill.

## 3. Failure scenarios

These are the situations the rules are written for. Walk a change through them to see which rules
apply to it.

Each scenario has a label (S for scenario) and a title. The rules refer to a scenario by both, as in
"scenario S3 (Network partition)", and link to its definition here.

### S1 Rolling restart

Gateways or brokers stop and are replaced one at a time. Their connections close, requests in flight
fail, and addresses may change.

### S2 Slow dependency

A broker, gateway or secondary storage responds, but much later than usual. Nothing fails outright.

### S3 Network partition

Packets to an address are dropped, so connects and requests hang instead of failing fast.

### S4 Overload

The cluster rejects requests (backpressure, resource exhausted) because it cannot keep up.

### S5 Recovery after an outage

A dependency comes back after minutes of downtime, and every client and queued item resumes at once.

### S6 Many clients or connections

The number of workers, clients or connections grows well beyond what tests use.

### S7 Long uptime

The process runs for days or weeks, through many reconnects and restarts of its dependencies.

The rules that follow are the pitfalls to check for while walking a change through these
scenarios. They are grouped by topic, and each rule's failure scenario names the scenario it
shows up in.

## 4. Timeouts and deadlines

A slow or unreachable dependency turns into a stuck caller when a call has no limit on how long it
may take. These rules make every wait end, and make the ends fit together.

### 4.1 Bound every remote call in time

Every call that crosses the network has a limit on how long it may take: to connect, to get a
response, and overall.

- **Look for:** HTTP, gRPC or database clients built without a connect or request timeout;
  timeouts set to zero, infinite or "disabled" by default; blocking calls on futures or responses
  without a timeout; new remote calls without a deadline.
- **Failure scenario:** in scenario [S3 (Network partition)](#s3-network-partition), a call without
  a limit can wait for minutes. Whatever waits on it (a thread, a connection, a lock) is stuck for
  that long.
- **Does not apply when:** the call is deliberately long-lived, such as a stream or a long poll,
  and the client can itself see that it is still alive (keepalive, heartbeat). Section 6 covers
  those. A server-side limit alone does not count: the client never observes it, so if the
  connection or the response is lost the client waits anyway. Opening the connection, and
  noticing that an open one has stalled, still need bounds of their own.
  Also when the call blocks a thread that serves other work: rule 5.1 covers it and wins, because
  the thread is held whether or not the call is bounded, so a bound alone would not fix it. A call
  only started on such a thread, completing elsewhere, holds nothing: 5.1 does not reach it, so it
  still needs a deadline under this rule.
- **Sources:** AWS Builders' Library, [*Timeouts, retries, and backoff with jitter*][aws-timeouts];
  [*Release It!*][release-it], Timeouts pattern and Integration Points anti-pattern.

### 4.2 Make timeouts fit together

Timeouts along one call path are consistent with each other: an inner timeout, multiplied by the
number of attempts and plus the backoff between them, fits within the outer deadline. The callee
stops working on a request once the caller's deadline has passed, so that no capacity is spent
producing an answer nobody is waiting for.

- **Look for:** a new or changed timeout without a look at the timeouts around it; retries inside
  a call that has its own deadline; a client request timeout shorter than the server's processing
  limit, or much longer than it; per-attempt timeouts that do not shrink with the remaining
  deadline.
- **Failure scenario:** in scenario [S2 (Slow dependency)](#s2-slow-dependency), the outer deadline
  expires while inner retries are still running. The caller gives up, but the work continues and
  keeps adding load, or the caller retries again on top of it.
- **Does not apply when:** the inner operation is cancelled when the outer deadline expires, and
  that cancellation reaches the server.
- **Sources:** gRPC, [*Deadlines*][grpc-deadlines] guide; AWS Builders' Library,
  [*Timeouts, retries, and backoff with jitter*][aws-timeouts].

## 5. Threads, capacity and shared resources

A thread, a permit or a connection that is held too long, or never given back, takes capacity from
everything else that depends on it. These rules cover what code may do on a shared thread, how
capacity is given back, and how one slow item is kept from holding up the rest.

### 5.1 Do not block shared threads

Threads that serve many tasks (event loops, gRPC and Netty callback threads, shared schedulers,
single-thread executors) never sleep, wait on I/O or wait to acquire a resource.

- **Look for:** `Thread.sleep`, blocking `get()` or `join()`, synchronous remote calls or blocking
  queue operations inside callbacks, scheduled tasks or code that runs on a shared executor.
- **Failure scenario:** in scenario [S2 (Slow dependency)](#s2-slow-dependency), one slow task
  blocks the shared thread, and every other task on it stops too, including unrelated ones.
- **Does not apply when:** the thread is dedicated to that one task, and blocking it affects
  nothing else. A virtual thread started for each task is such a thread: waiting releases the
  carrier thread. A virtual thread that serves many tasks, such as the worker of a single-thread
  executor, is shared like any other thread, and one that is pinned (inside `synchronized` or a
  native call on Java 21) keeps its carrier thread, so this rule applies to both. When a call is
  both unbounded in time and on a shared thread, this rule wins over 4.1.
- **Sources:** [*Release It!*][release-it], Blocked Threads anti-pattern.

### 5.2 Release capacity on every path

Permits, counters and other capacity limits that are taken for a unit of work are given back on
every way that work ends: success, failure, rejection, exception, timeout and cancellation.

- **Look for:** an acquire without a matching release in `finally`; counters increased in one
  place and decreased only on the success path; catch blocks that swallow an exception without
  undoing what was taken.
- **Failure scenario:** under scenarios [S1 (Rolling restart)](#s1-rolling-restart) or
  [S4 (Overload)](#s4-overload), the error paths run far more often than in tests. Each one leaks a
  bit of capacity, until the component believes it is full and stops taking work.
- **Does not apply when:** the capacity is owned by a resource that is closed as a whole on
  failure, and closing it releases everything.
- **Sources:** Java SE [`Semaphore`][java-semaphore] documentation (release in `finally`);
  [*Release It!*][release-it], Steady State pattern.

### 5.3 Keep one slow item or path from holding up others

Independent items are not handled one after another, because then one slow item holds up all the
rest: a loop that notifies each subscriber in turn makes the healthy ones wait for the one that
hangs. Users of a shared limit, such as a pool or a set of permits, each keep a share, so one busy
user cannot take all of it: one feature's slow calls should not hold every connection of a pool
that another feature needs too. This differs from rule 5.1: the delay comes from how the work is
lined up, even on threads that serve nothing else.

- **Look for:** a loop or a single worker that handles independent items or targets in turn, where
  one of them can block; a pool, set of permits or queue shared by several users, with no cap per
  user or other guarantee that each gets a share.
- **Failure scenario:** in scenario [S2 (Slow dependency)](#s2-slow-dependency), the first slow item
  delays every item behind it. Items that were ready are delayed until they time out, or one path
  never gets capacity.
- **Does not apply when:** the items must be processed in order, and that ordering is documented.
- **Sources:** [*Release It!*][release-it], Blocked Threads anti-pattern; Dean and Barroso,
  [*The tail at scale*][tail-at-scale].

## 6. Connection and stream lifecycle

Connections, streams and scheduled tasks start, end and restart many times in a long-running
system. These rules cover how code behaves at each of those points, from an unexpected ending to an
orderly shutdown.

### 6.1 Recover from every way a connection or stream can end

Long-lived connections, streams and long polls can end for many reasons: the server closes them, an
idle or age limit is reached, a keepalive fails, the instance is replaced. When the cause is
temporary, the client recovers without a restart, and no such ending leaves it in a state from which
it stops trying. When the cause is permanent, such as rejected credentials, revoked authorization or
an incompatible configuration, retrying cannot help: the client stops and reports the reason.

- **Look for:** a new way for a connection or stream to end for a temporary cause without a matching
  recovery path; recovery that depends on a callback that some ends do not trigger; states the
  component can enter but never leave on its own.
- **Failure scenario:** in scenarios [S1 (Rolling restart)](#s1-rolling-restart) or
  [S7 (Long uptime)](#s7-long-uptime), a stream ends in a way the code did not expect. The component
  stays connected but idle, or stops working altogether, until someone restarts it.
- **Does not apply when:** the end is final by design, such as an explicit close by the user, or the
  cause is permanent and the client reports it instead of retrying.
- **Sources:** gRPC proposal A9, [*Server-side connection management*][grpc-a9]; gRPC,
  [*Keepalive*][grpc-keepalive] guide.

### 6.2 Expect endpoints to change during restarts

During a rolling restart, the addresses behind a service change. A client that resolved them
earlier may try addresses where nothing is listening anymore.

- **Look for:** addresses resolved once and kept; no re-resolution after connection failures.
- **Failure scenario:** in scenario [S1 (Rolling restart)](#s1-rolling-restart), the client keeps
  trying addresses of instances that no longer exist, and requests fail or wait until it reaches one
  that is running.
- **Does not apply when:** the client connects through a stable virtual address, and something
  else routes only to running instances.
- **Sources:** Kubernetes documentation, [*Pod lifecycle*][k8s-pod-lifecycle] (termination) and
  [*Service*][k8s-service] (headless Services).

### 6.3 Schedule periodic work exactly once

Restarts, reconnects and recoveries do not schedule the same periodic task again while an earlier
instance of it is still scheduled.

- **Look for:** `schedule` calls in a start, resume or recover path without cancelling or checking
  the previous task; listeners registered again on every reconnect.
- **Failure scenario:** in scenario [S7 (Long uptime)](#s7-long-uptime), each recovery adds another
  copy of the task. After many recoveries the work runs many times as often as intended.
- **Does not apply when:** the task is idempotent and cheap, and running it more often is
  harmless.
- **Sources:** [*Release It!*][release-it], Steady State pattern.

### 6.4 Shut down in order

On shutdown, a component stops accepting new work first, then finishes or hands back the work in
flight, then closes its connections.

- **Look for:** connections closed before in-flight requests complete; no drain period; work in
  flight that is neither completed nor returned when the component stops.
- **Failure scenario:** in scenario [S1 (Rolling restart)](#s1-rolling-restart), every restart fails
  the requests in flight, and work that was taken but not finished waits for a timeout before anyone
  else can take it.
- **Does not apply when:** the in-flight work is safe to drop and is retried elsewhere at once.
- **Sources:** Kubernetes documentation, [*Pod lifecycle*][k8s-pod-lifecycle] (termination of pods).

## 7. Configuration defaults

A default is a decision made for every deployment that does not override it. These rules cover
changing one, keeping the settings of the two sides of a connection compatible, and rejecting bad
values early.

### 7.1 Treat a changed default as a behavior change

A new or changed default changes the behavior of every installation that does not set the value.
Its effect on all components that depend on it is reviewed like a code change.

- **Look for:** a changed default value in `defaults.yaml`, a configuration class or a client
  builder, without a description of who is affected; a changed default for a timeout, interval or
  limit; an option that was off by default being turned on.
- **Failure scenario:** in the scenario that the changed setting governs, a default that is right
  for one problem changes the behavior of clients and long-running calls that nobody checked. A
  timeout default plays out in [S2 (Slow dependency)](#s2-slow-dependency) or
  [S3 (Network partition)](#s3-network-partition), a keepalive default in
  [S1 (Rolling restart)](#s1-rolling-restart) or [S7 (Long uptime)](#s7-long-uptime), and a limit or
  an interval in [S4 (Overload)](#s4-overload) or
  [S6 (Many clients or connections)](#s6-many-clients-or-connections). An option that is newly on by
  default plays out in the scenario of the behavior it enables, such as a reconnect option in
  [S5 (Recovery after an outage)](#s5-recovery-after-an-outage). Tests with few clients do not show
  it, and the regression appears only under real load.
- **Does not apply when:** the default changes nothing that callers, peers or the component's own
  failure handling can observe, such as a default log format.
- **Sources:** Google SRE book, [*Addressing cascading failures*][sre-cascading] (changes to limits
  and settings); AWS Builders' Library,
  [*Timeouts, retries, and backoff with jitter*][aws-timeouts].

### 7.2 Keep settings on both sides compatible

Settings that the client and the server both have (keepalive intervals, message size limits,
connection limits) work together. Timeouts are covered by rule 4.2.

- **Look for:** a client setting changed without checking the server's matching setting, or the
  other way around; keepalive pings more frequent than the server permits.
- **Failure scenario:** in scenarios
  [S6 (Many clients or connections)](#s6-many-clients-or-connections) or
  [S7 (Long uptime)](#s7-long-uptime), the server closes connections it considers misbehaving, or
  rejects messages and connections beyond its own limits.
- **Does not apply when:** the setting is local and the other side has no counterpart, or it is a
  timeout, which rule 4.2 covers.
- **Sources:** gRPC, [*Keepalive*][grpc-keepalive] guide; gRPC proposal A9,
  [*Server-side connection management*][grpc-a9].

### 7.3 Validate configured values at the edges

Durations, sizes and counts are checked for zero, negative and very large values, and for values
that overflow when added to a timestamp or multiplied.

- **Look for:** durations converted to deadlines without a bound; `Duration.ZERO` or a maximum
  value with an undocumented meaning; sizes and counts used without a range check.
- **Failure scenario:** in scenario [S2 (Slow dependency)](#s2-slow-dependency), an operator raises
  a timeout so that slow calls can finish. A value meant as "no limit" overflows into a deadline in
  the past, and every call fails at once. A value of zero turns a limit off, or blocks everything.
- **Does not apply when:** the configuration layer already validates the value, and the check is
  covered by a test.
- **Sources:** Java SE [`java.time.Duration`][java-duration] documentation.

## 8. Observability of failures

A failure that nobody can see cannot be diagnosed, or even confirmed. These rules cover what to
count and log when requests are rejected or fail, without flooding the logs when it happens at
scale.

### 8.1 Count rejections and errors where they happen

The metrics that count successful requests also count rejected and failed ones, under a label with a
small fixed set of values, such as the outcome or the rejection reason, so that an operator can tell
overload apart from failure and from idleness.

- **Look for:** early returns or rejections that skip the metrics the normal path records; errors
  counted under a generic label; a label whose value comes from the request, such as an ID or an
  error message; a new failure path without a metric.
- **Failure scenario:** in scenario [S4 (Overload)](#s4-overload), the metrics show no load and no
  errors while every request is rejected, and operators look in the wrong place.
- **Does not apply when:** a metric for that path already exists elsewhere and is documented.
- **Sources:** Google SRE book, [*Monitoring distributed systems*][sre-monitoring].

### 8.2 Rate-limit logs on paths that run for every failure

Logging on a path that runs once per failed or rejected item is rate limited or aggregated.

- **Look for:** `warn` or `error` logs in a per-item failure or rejection path; stack traces
  logged for expected conditions. In the broker and gateway, prefer the existing
  `ThrottledLogger`, held per instance.
- **Failure scenario:** in scenario [S4 (Overload)](#s4-overload), logging floods the output, costs
  CPU and I/O when the system has least to spare, and hides the first message that explained the
  cause.
- **Does not apply when:** the path runs at most a few times, such as during startup.
- **Sources:** Google SRE book, [*Monitoring distributed systems*][sre-monitoring];
  [*Release It!*][release-it], Steady State pattern.

## 9. Retries, backoff and reconnects

A retry turns a short failure into more load on the part that already failed. These rules cover
how, how often and what to retry, and how to keep many clients from retrying together.

### 9.1 Back off exponentially, with a cap and jitter

Retries and reconnect attempts wait longer after each failure, up to a maximum, with randomness
added so that clients do not retry in step.

- **Look for:** fixed retry delays; retry or reconnect loops without any delay; exponential
  backoff without jitter; backoff that is never reset after a success, or reset too early.
- **Failure scenario:** in scenario [S5 (Recovery after an outage)](#s5-recovery-after-an-outage), a
  dependency comes back and every client retries at the same moment, overloading it again. With
  fixed delays, the clients stay in step after every attempt.
- **Does not apply when:** the operation is triggered by a user or caller who gets the error
  back, and nothing retries automatically.
- **Sources:** AWS Architecture Blog, [*Exponential backoff and jitter*][aws-backoff-jitter]; gRPC,
  [*Connection backoff protocol*][grpc-backoff].

### 9.2 Retry only what can succeed, and only a bounded number of times

Errors are sorted into kinds, and each kind is handled on purpose: a transient failure may be
retried, a permanent one is reported, an overload signal is handled under rule 9.3. Retries stop
after a limit.

- **Look for:** a catch-all that retries every exception; retries of validation or permission
  errors; retry loops without a maximum number of attempts or total time; error handling that
  treats different causes the same way when they need different responses.
- **Failure scenario:** in scenario
  [S6 (Many clients or connections)](#s6-many-clients-or-connections), a request that can never
  succeed is retried forever by many clients, using threads and connections and adding load, while
  the callers never learn why it failed.
- **Does not apply when:** the retry is the explicit, documented contract of the operation, for
  example a background loop that must keep trying. Then only the limit on attempts is waived: the
  loop follows rules 9.1 and 9.3 and still reports a failure that retrying cannot fix.
- **Sources:** AWS Builders' Library, [*Timeouts, retries, and backoff with jitter*][aws-timeouts];
  gRPC proposal A6, [*Client retries*][grpc-a6].

### 9.3 Do not retry into overload

When the system signals that it is overloaded, clients and the gateway reduce the load they send
instead of sending the same requests again. Retries happen in one layer only.

- **Look for:** retries on backpressure or resource-exhausted responses without backoff; a retry
  in a layer that calls another layer which also retries; no retry budget or token bucket for
  automatic retries.
- **Failure scenario:** in scenario [S4 (Overload)](#s4-overload), every rejected request comes back
  again at once. Retries in two layers multiply: three attempts in each of two layers send up to
  nine requests for one call. The overload lasts longer, or never ends.
- **Does not apply when:** the retry goes to a different, healthy target, and the overload signal
  is specific to the first one.
- **Sources:** Google SRE book, [*Addressing cascading failures*][sre-cascading] and
  [*Handling overload*][sre-overload]; AWS Builders' Library,
  [*Timeouts, retries, and backoff with jitter*][aws-timeouts].

### 9.4 Retry only idempotent or deduplicated work

An operation that may be retried, or delivered twice, leaves the system in the same state whether
it runs once or twice. The response may differ: a duplicate that is detected and rejected is fine.

- **Look for:** automatic retries of commands that create or change state without a request ID or
  other deduplication that the server enforces for the whole retry window (a business ID stops a
  duplicate process instance only when uniqueness enforcement is on and the first instance is
  still active); retries after a timeout, where the first attempt may still have succeeded.
- **Failure scenario:** in scenario [S2 (Slow dependency)](#s2-slow-dependency), a request times out
  on the client but succeeds on the server. The retry runs it a second time and creates a duplicate.
- **Does not apply when:** the server rejects the second attempt as a duplicate, the operation is
  idempotent by design, or the failure guarantees that the request never ran, such as a refused
  connection or a rejection before processing.
- **Sources:** AWS Builders' Library,
  [*Making retries safe with idempotent APIs*][aws-idempotent-apis]; gRPC proposal A6,
  [*Client retries*][grpc-a6] (transparent retries).

### 9.5 Spread out work that would otherwise happen in step

Work that many clients, connections or instances start at the same time, because of a shared timer,
a restart or one shared event, is spread out with jitter, as the Raft election timeout is.

- **Look for:** fixed-interval timers that start at the same moment on every instance; caches,
  tokens or connections that all expire after the same fixed duration; many components reacting
  to one event at the same moment.
- **Failure scenario:** in scenario
  [S6 (Many clients or connections)](#s6-many-clients-or-connections), thousands of clients refresh,
  reconnect or poll in the same second. The load arrives in spikes, and latency rises for everyone
  during each spike.
- **Does not apply when:** the participants are few and fixed, and doing the work at the same time
  cannot overload a dependency or disturb coordination between them.
- **Sources:** AWS Architecture Blog, [*Exponential backoff and jitter*][aws-backoff-jitter]; AWS
  Builders' Library, [*Timeouts, retries, and backoff with jitter*][aws-timeouts].

## 10. Overload and work amplification

When demand exceeds capacity, a system has to slow down on purpose instead of collapsing. These
rules cover limiting queues, not adding work while the system is unhealthy, rejecting early, and
the backlog after recovery.

### 10.1 Bound queues and buffers

Every queue, buffer and in-memory backlog has a limit, and it is clear what happens when the limit
is reached: reject, drop, or block the producer.

- **Look for:** unbounded queues, lists or maps that grow with load; executors with unbounded work
  queues; buffering of responses or requests without a size limit.
- **Failure scenario:** in scenarios [S2 (Slow dependency)](#s2-slow-dependency) or
  [S4 (Overload)](#s4-overload), the queue keeps growing. Memory runs out, or items wait so long
  that they time out before they are processed and all the work done on them is wasted.
- **Does not apply when:** the size is bounded by something else that is enforced, such as a
  limit on in-flight requests that caps how many items can wait.
- **Sources:** AWS Builders' Library,
  [*Avoiding insurmountable queue backlogs*][aws-queue-backlogs]; [*Release It!*][release-it], Back
  Pressure pattern.

### 10.2 Do not do more work per request when the system is unhealthy

Failure handling does not multiply the load: rejecting, failing or retrying an item costs less
than processing it, not more.

- **Look for:** failure handling that makes additional remote calls or fans out; fallbacks that
  call another, more expensive path; error handling whose cost grows with the number of failures.
- **Failure scenario:** in scenario [S4 (Overload)](#s4-overload), every rejection triggers more
  requests to the cluster that is already overloaded. The extra load keeps it overloaded after the
  original cause is gone, which is how a short spike becomes a long outage.
- **Does not apply when:** the extra work is constant per failure and much cheaper than the
  original request, and it is needed for correctness.
- **Sources:** Google SRE book, [*Addressing cascading failures*][sre-cascading]; Bronson et al.,
  [*Metastable failures in distributed systems*][metastable-bronson]; AWS Builders' Library,
  [*Avoiding fallback in distributed systems*][aws-fallback].

### 10.3 Reject early, cheaply and with a reason

When work must be refused, it is refused before expensive processing starts, with a response that
tells the caller it is an overload condition.

- **Look for:** limits checked after the work is done; overload reported as a generic error;
  rejections that are hard to tell apart from bugs.
- **Failure scenario:** in scenario [S4 (Overload)](#s4-overload), the cluster spends its capacity
  on requests it rejects at the end, and clients cannot tell that they should back off.
- **Does not apply when:** the check needs the result of the work, and the work is cheap.
- **Sources:** AWS Builders' Library, [*Using load shedding to avoid overload*][aws-load-shedding];
  Google SRE book, [*Handling overload*][sre-overload].

### 10.4 Plan for the backlog after recovery

When a dependency comes back, the work that piled up does not all arrive at once, and new work is
not stuck behind old work that has already timed out.

- **Look for:** catch-up loops that process a backlog without a rate limit; old items processed
  before new ones when the old ones are probably expired; no way to drop work that is no longer
  useful.
- **Failure scenario:** in scenario [S5 (Recovery after an outage)](#s5-recovery-after-an-outage),
  the backlog overloads the dependency again right after it recovers, and the system never gets back
  to normal.
- **Does not apply when:** the backlog is small and bounded by rule 10.1.
- **Sources:** AWS Builders' Library,
  [*Avoiding insurmountable queue backlogs*][aws-queue-backlogs]; Huang et al.,
  [*Metastable failures in the wild*][metastable-huang].

## Sources

- AWS Builders' Library:
  [Timeouts, retries, and backoff with jitter][aws-timeouts],
  [Avoiding insurmountable queue backlogs][aws-queue-backlogs],
  [Using load shedding to avoid overload][aws-load-shedding],
  [Avoiding fallback in distributed systems][aws-fallback],
  [Making retries safe with idempotent APIs][aws-idempotent-apis]
- AWS Architecture Blog:
  [Exponential backoff and jitter][aws-backoff-jitter]
- Google SRE book:
  [Handling overload][sre-overload],
  [Addressing cascading failures][sre-cascading],
  [Monitoring distributed systems][sre-monitoring]
- Michael Nygard,
  [Release It!, second edition][release-it]:
  stability anti-patterns and patterns
- Bronson et al.,
  [Metastable failures in distributed systems][metastable-bronson]
  (HotOS 2021)
- Huang et al.,
  [Metastable failures in the wild][metastable-huang]
  (OSDI 2022)
- Dean and Barroso, [The tail at scale][tail-at-scale]
- gRPC: [Connection backoff protocol][grpc-backoff],
  [Keepalive][grpc-keepalive],
  [Deadlines][grpc-deadlines],
  [A6 Client retries][grpc-a6],
  [A9 Server-side connection management][grpc-a9]
- Kubernetes: [Pod lifecycle][k8s-pod-lifecycle],
  [Service][k8s-service]
- Java SE:
  [`Semaphore`][java-semaphore],
  [`Duration`][java-duration]
- Camunda: [Backpressure][camunda-backpressure], [Reliability testing][camunda-reliability-testing]

[aws-timeouts]: https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/
[aws-queue-backlogs]: https://aws.amazon.com/builders-library/avoiding-insurmountable-queue-backlogs/
[aws-load-shedding]: https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload/
[aws-fallback]: https://aws.amazon.com/builders-library/avoiding-fallback-in-distributed-systems/
[aws-idempotent-apis]: https://aws.amazon.com/builders-library/making-retries-safe-with-idempotent-APIs/
[aws-backoff-jitter]: https://aws.amazon.com/blogs/architecture/exponential-backoff-and-jitter/
[sre-overload]: https://sre.google/sre-book/handling-overload/
[sre-cascading]: https://sre.google/sre-book/addressing-cascading-failures/
[sre-monitoring]: https://sre.google/sre-book/monitoring-distributed-systems/
[release-it]: https://pragprog.com/titles/mnee2/release-it-second-edition/
[metastable-bronson]: https://sigops.org/s/conferences/hotos/2021/papers/hotos21-s11-bronson.pdf
[metastable-huang]: https://www.usenix.org/conference/osdi22/presentation/huang-lexiang
[tail-at-scale]: https://research.google/pubs/the-tail-at-scale/
[grpc-backoff]: https://github.com/grpc/grpc/blob/master/doc/connection-backoff.md
[grpc-keepalive]: https://grpc.io/docs/guides/keepalive/
[grpc-deadlines]: https://grpc.io/docs/guides/deadlines/
[grpc-a6]: https://github.com/grpc/proposal/blob/master/A6-client-retries.md
[grpc-a9]: https://github.com/grpc/proposal/blob/master/A9-server-side-conn-mgt.md
[k8s-pod-lifecycle]: https://kubernetes.io/docs/concepts/workloads/pods/pod-lifecycle/
[k8s-service]: https://kubernetes.io/docs/concepts/services-networking/service/
[java-semaphore]: https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Semaphore.html
[java-duration]: https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/time/Duration.html
[camunda-backpressure]: zeebe/backpressure.md
[camunda-reliability-testing]: testing/reliability-testing.md

