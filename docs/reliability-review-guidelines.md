# Reliability review guidelines

> **Audience:** engineers who write or review code that calls other services, runs on shared
> threads or ships defaults. The `reliability-review` skill reads this document to review changes.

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
- [7. Threads, capacity and shared resources](#7-threads-capacity-and-shared-resources)
- [8. Connection and stream lifecycle](#8-connection-and-stream-lifecycle)
- [9. Configuration defaults](#9-configuration-defaults)
- [10. Observability of failures](#10-observability-of-failures)
- [11. Sources](#11-sources)

## 1. Scope

The rules are general: they apply to any code that calls over the network, runs on shared threads
or ships defaults, including the communication between brokers and gateways. The files the
`reliability-review` skill reviews are narrower on purpose; see its Scope section.

## 2. How to read a rule

Every rule has the same parts, in the same order: the rule itself, **Look for**, **Failure
scenario**, **Does not apply when** and **Sources**. When two rules fit the same code, the "Does
not apply when" of one says which wins, and the problem is reported once, under that rule. If
neither says, the lower-numbered rule wins. The steps of a review are in the `reliability-review`
skill.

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

The rules that follow are the pitfalls to check for while walking a change through these
scenarios. They are grouped by topic, and each rule's failure scenario names the scenario it
shows up in.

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
- **Failure scenario:** in scenario S2, the outer deadline expires while inner retries are still
  running. The caller gives up, but the work continues and keeps adding load, or the caller
  retries again on top of it.
- **Does not apply when:** the inner operation is cancelled when the outer deadline expires, and
  that cancellation reaches the server.
- **Sources:** gRPC, [*Deadlines*][grpc-deadlines] guide; AWS Builders' Library,
  [*Timeouts, retries, and backoff with jitter*][aws-timeouts].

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
- **Sources:** [*Release It!*][release-it], Blocked Threads anti-pattern.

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
- **Sources:** Java SE [`Semaphore`][java-semaphore] documentation (release in `finally`);
  [*Release It!*][release-it], Steady State pattern.

### 7.3 Keep one slow item or path from holding up others

Work that is independent is not processed in a way that makes it wait for the slowest item, and
when several paths share one limit, none of them can be starved.

- **Look for:** independent items or sources processed in sequence, where one of them can block;
  a shared limit with no guarantee that every user of it eventually gets a share.
- **Failure scenario:** in scenario S2, the first slow item delays every item behind it. Items
  that were ready are delayed until they time out, or one path never gets capacity.
- **Does not apply when:** the items must be processed in order, and that ordering is documented.
- **Sources:** [*Release It!*][release-it], Blocked Threads anti-pattern; Dean and Barroso,
  [*The tail at scale*][tail-at-scale].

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
