# A closing REST job worker cancels its own pending long polls

**DRI**: Alexandre Janoni

**Status**: In review (8.11)

**Deciders**
- Alexandre Janoni
- Philipp Ossler (saig0)

**Purpose**: Defines how a REST job worker stops its pending long-polling job activations when it closes, so that they can't activate jobs that no client receives.

**Audience**: Engineers who work on the Java client job worker, the REST gateway job activation (`zeebe/gateway`, `zeebe/gateway-rest`), and Camunda Process Test (CPT).

## Context

A REST job worker activates jobs with long-polling requests. The gateway holds a request until jobs are available or the request times out. When the worker closes, the gateway doesn't see that the connection is gone, because a proxy or a port mapping sits between the client and the gateway (#48999, #49760). A spike on 8.11 showed this for HTTP/1.1 and HTTP/2, through Docker's port proxy and also inside the container. The gateway holds the request until it times out. If a job arrives before then, the request activates the job, and no client receives it. The job is lost until its timeout.

CPT shows this between test cases. A worker of the previous test case leaves a pending poll that activates the next test case's job, and the test waits until the job times out (#62521). With `data-deletion-mode: none`, nothing cancels these polls. This affects every runtime, including remote runtimes such as C8 Run and SaaS (#64034), and it also affects production workers that close while their polls are pending.

## Decision

**D1. A closing REST job worker asks the cluster to cancel its pending long polls.**
When a worker closes, it stops polling and then sends one best-effort cancel request through the REST API. A failed cancel never fails the close. gRPC workers don't send it: grpc-java turns the HTTP/2 stream reset into a server-side cancellation. The REST path has no equivalent today: the gateway serves HTTP/1.1, plain-HTTP clients never negotiate HTTP/2, and Tomcat's async requests don't report a reset of an idle request (#48999, #66027).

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

- **Detect the closed connection in the gateway.** This needs no API change, but proxies and port mappings hide the disconnect for HTTP/1.1 and HTTP/2. The gateway can't rely on the connection state.
- **Cancel by principal, worker name and job type.** This needs no new property on activation requests. But processes that share credentials and a worker name cancel each other's polls. Examples are the default worker name, an application and its tests on a shared cluster, and every caller of an unprotected API. Because a worker cancels automatically on close, this changes behavior in production as well as in tests.
- **A management endpoint that cancels all polls of a gateway (#72435).** This works for a runtime that CPT manages. But the endpoint is turned off by default and isn't available on remote runtimes such as C8 Run, SaaS or Test Studio. It also cancels the polls of all workers.

## Consequences

- Closed REST workers no longer take jobs, on every runtime. CPT needs no extra cleanup step for this, and `data-deletion-mode: none` works with REST workers.
- The REST API gets a new endpoint and a new `workerInstanceId` property on job activation, and these have to stay supported. Other REST clients that leave out the id keep the current behavior.
- Every cancel is sent to all gateways, which is one cluster event for each worker close. Each gateway keeps a short-lived set of cancelled ids.
- The cancel is best effort. A worker that crashes or can't reach the cluster still leaves its polls until they time out.
- The cancel uses the same id in every physical tenant. Cancels in different tenants don't interfere, because D3 scopes matching to the tenant.

## Source

- [camunda/camunda#62521](https://github.com/camunda/camunda/issues/62521): stale CPT job workers with `data-deletion-mode: none`, including the [implementation options](https://github.com/camunda/camunda/issues/62521) and the [decision](https://github.com/camunda/camunda/issues/62521#issuecomment-7551021668)
- [camunda/camunda#72435](https://github.com/camunda/camunda/pull/72435): the managed-runtime actuator that was not merged
- [camunda/camunda#64034](https://github.com/camunda/camunda/issues/64034): CPT on remote environments
- [camunda/camunda#48999](https://github.com/camunda/camunda/issues/48999), [#49760](https://github.com/camunda/camunda/issues/49760): disconnects hidden by proxies
- [temporalio/api `ShutdownWorker`](https://github.com/temporalio/api/blob/master/temporal/api/workflowservice/v1/request_response.proto): a similar design that uses a worker id generated by the client

