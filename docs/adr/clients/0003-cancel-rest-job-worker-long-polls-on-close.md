# A closing REST job worker cancels its own pending long polls

**DRI**: Alexandre Janoni

**Status**: In review (8.11)

**Deciders**
- Alexandre Janoni
- Philipp Ossler (saig0)

**Purpose**: Defines how a REST job worker stops its pending long-polling job activations when it closes, so that they can't activate jobs that no client receives.

**Audience**: Engineers who work on the Java client job worker, the REST gateway job activation (`zeebe/gateway`, `zeebe/gateway-rest`), and Camunda Process Test (CPT).

## Context

A REST job worker activates jobs with long-polling requests. The gateway holds a request until jobs are available or the request times out. When the worker closes, the gateway doesn't notice and holds the request until it times out. If a job arrives before then, the request activates the job, and no client receives it. The job is lost until its timeout.

The gateway doesn't notice for two reasons:

- **HTTP/1.1, the gateway's only protocol by default.** The gateway doesn't enable HTTP/2, and the Java client doesn't negotiate it over plain HTTP. Over HTTP/1.1, Tomcat doesn't report a closed connection to a pending async request, so the poll runs until its timeout. This is a limit of the transport.
- **HTTP/2, the gap in our code.** Over HTTP/2, Tomcat does report a stream reset (`RST_STREAM`) and a closed connection. But the activation's `DeferredResult` has no `onError` callback, so the gateway ignores the report (#66027).

A test on Spring Boot 4.2.0 and Tomcat 11.0.30, the versions this repository uses, confirmed both: a pending long-polling POST was cancelled within about 1 ms of an HTTP/2 `RST_STREAM` once `onError` was wired, while over HTTP/1.1 it got no notification and ran to its timeout. A CPT remote test with the real Java client and a gateway patched to wire `onError` showed the same: with a shared job type and five runs, all passed over TLS with HTTP/2, and four of five failed over HTTP/1.1. Those runs went through the Docker Desktop port proxy, which hides HTTP/1.1 disconnects (#49424) but passed HTTP/2 through. So the limit is a proxy or ingress that terminates HTTP and talks HTTP/1.1 to the gateway, not every proxy.

CPT shows this between test cases. A worker of the previous test case leaves a pending poll that activates the next test case's job, and the test waits until the job times out (#62521). With `data-deletion-mode: none`, nothing cancels these polls. This affects every runtime, including remote runtimes such as C8 Run and SaaS (#64034), and it also affects production workers that close while their polls are pending.

## Decision

**D1. A closing REST job worker asks the cluster to cancel its pending long polls.**
When a worker closes, it stops polling and then sends one best-effort cancel request through the REST API. A failed cancel never fails the close. gRPC workers don't send it: grpc-java turns the HTTP/2 stream reset into a server-side cancellation. The REST path has no equivalent by default, because the gateway serves HTTP/1.1, which doesn't report a closed connection (see Context).

**D2. Each worker identifies its polls with a `workerInstanceId` that it generates.**
When it starts, the worker generates a random, unguessable id, which is different from the user-visible `worker` name. It sends the id as a body property on every activation request and on the cancel. The body property follows the API style. A client only connects to a cluster of the same or a newer version, so older clusters never receive the property.

**D3. A cancel matches only polls with the same physical tenant, `workerInstanceId` and authenticated principal.**
The cancel needs no permission beyond authentication. The id is unguessable and bound to the principal, so a caller can only cancel its own polls. The response doesn't tell the caller whether any poll matched.

**D4. The receiving gateway broadcasts the cancel to all gateways.**
Any gateway can hold a poll, so the receiving gateway sends the cancel to all gateways of the physical tenant through the cluster event service. This is the same mechanism as the jobs-available notification.

**D5. Cancelling never loses an activated job.**
A matching poll that already received jobs from a broker is completed, and its jobs are delivered. Other matching polls are completed without jobs.

**D6. Gateways remember cancelled ids for a short time.**
A poll can still be on its way to the gateway when the cancel arrives. For about one to two times the maximum request timeout, a poll with a cancelled id is answered at once without jobs.

## Alternatives considered

- **Detect the closed connection in the gateway.** This needs no API change, and it works over HTTP/2 once the activation request wires `onError` (#66027). But the gateway serves HTTP/1.1 by default, and HTTP/1.1 doesn't report a closed connection, so this alone doesn't fix the default setup. It is worth doing in addition to the cancel, not instead of it.
- **Enable HTTP/2 on the gateway.** With `onError` wired, HTTP/2 lets the gateway see a closed worker without an API change, and it also covers workers that crash. But enabling it by default changes how existing clients behave after an upgrade, which the [backward compatibility policy](../../zeebe/backward-compatibility.md) doesn't allow:
  - Over TLS, every client that supports HTTP/2 switches to it without notice.
  - A client that upgrades plain HTTP to h2c gets a 413 on the first request of a connection when the body is larger than Tomcat's `maxSavePostSize` (4 KB by default), as in #51217.
  - Tomcat accepts at most 100 concurrent streams per connection, so pending polls beyond that on one connection are refused.
  - Tomcat's HTTP/2 vulnerabilities start to apply, and the change affects every application on the same server, not only the REST API.

  As an opt-in that is off by default, it helps only where HTTP/2 reaches the gateway. A proxy or ingress that terminates HTTP, such as SaaS or an OpenShift edge route, talks HTTP/1.1 to the gateway, and a client on plain HTTP, such as a CPT-managed runtime, would also need an option to force HTTP/2. It can be a documented opt-in in addition to the cancel, not instead of it.
- **Cancel by principal, worker name and job type.** This needs no new property on activation requests. But processes that share credentials and a worker name cancel each other's polls. Examples are the default worker name, an application and its tests on a shared cluster, and every caller of an unprotected API. Because a worker cancels automatically on close, this changes behavior in production as well as in tests.
- **A management endpoint that cancels all polls of a gateway (#72435).** This works for a runtime that CPT manages. But the endpoint is turned off by default and isn't available on remote runtimes such as C8 Run, SaaS or Test Studio. It also cancels the polls of all workers.

## Consequences

- Closed REST workers no longer take jobs, on every runtime. CPT needs no extra cleanup step for this, and `data-deletion-mode: none` works with REST workers.
- The REST API gets a new endpoint and a new `workerInstanceId` property on job activation, and these have to stay supported. Other REST clients that leave out the id keep the current behavior.
- Every cancel is sent to all gateways, which is one cluster event for each worker close. Each gateway keeps a short-lived set of cancelled ids.
- The cancel is best effort. A worker that crashes or can't reach the cluster still leaves its polls until they time out.
- The cancel uses the same id in every physical tenant. Cancels in different tenants don't interfere, because D3 scopes matching to the tenant.
- Wiring `onError` on the activation `DeferredResult` stays a separate follow-up (#66027). With it, gateways that serve HTTP/2 also end the poll of a client that disconnects without closing cleanly. The handler must cancel the future that the long-polling cleanup waits on, not the one `handleAsync` returns, or the poll stays registered.

## Source

- [camunda/camunda#62521](https://github.com/camunda/camunda/issues/62521): stale CPT job workers with `data-deletion-mode: none`, including the [implementation options](https://github.com/camunda/camunda/issues/62521) and the [decision](https://github.com/camunda/camunda/issues/62521#issuecomment-7551021668)
- [camunda/camunda#72435](https://github.com/camunda/camunda/pull/72435): the managed-runtime actuator that was not merged
- [camunda/camunda#64034](https://github.com/camunda/camunda/issues/64034): CPT on remote environments
- [camunda/camunda#48999](https://github.com/camunda/camunda/pull/48999), [#49760](https://github.com/camunda/camunda/pull/49760): earlier attempts to detect a REST client disconnect in the gateway, closed without merging
- [camunda/camunda#66027](https://github.com/camunda/camunda/issues/66027): REST long polls not cancelled on client disconnect
- [camunda/camunda#49424](https://github.com/camunda/camunda/pull/49424): the purge cancels pending REST long polls, because the Docker port proxy hides HTTP/1.1 disconnects
- [camunda/camunda#51217](https://github.com/camunda/camunda/issues/51217): 413 on the h2c upgrade in Management Identity, which enables HTTP/2
- [Backward compatibility policy](../../zeebe/backward-compatibility.md): why HTTP/2 can't be enabled by default
- [temporalio/api `ShutdownWorker`](https://github.com/temporalio/api/blob/master/temporal/api/workflowservice/v1/request_response.proto): a similar design that uses a worker id generated by the client

