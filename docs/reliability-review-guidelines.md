# Reliability review guidelines: clients, gateway and configuration

> **Audience:** engineers who change or review the Java client, the gateway or configuration
> defaults. The `reliability-review` skill reads this document to review such changes.

These rules describe how client, gateway and configuration code should behave when something
goes wrong: a dependency is slow, an instance restarts, the cluster is overloaded. Each rule says
what to look for in a change, the failure it prevents, and when it does not apply.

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
- [11. Sources](#11-sources)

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

## 2. How to read a rule

Every rule has the same parts, in the same order: the rule itself, **Look for**, **Failure
scenario**, **Does not apply when** and **Sources**. When two rules fit the same code, the "Does
not apply when" of one says which wins, and the problem is reported once, under that rule. The
steps of a review are in the `reliability-review` skill.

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

