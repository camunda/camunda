# Camunda Load Tester

This project contains code for the starter and worker, which are used during our benchmarks.
It is a Spring Boot application using the `camunda-spring-boot-starter`.

The Camunda Load Tester can be configured and deployed using [the
`camunda-load-tests` Helm
chart](https://camunda.github.io/camunda-load-tests-helm/).

## Running locally

The application uses Spring profiles to select the role:

```bash
# Run as starter (creates process instances)
java -jar target/camunda-load-tester-*.jar --spring.profiles.active=starter

# Run as worker (completes jobs)
java -jar target/camunda-load-tester-*.jar --spring.profiles.active=worker
```

Configuration is in `src/main/resources/application.yaml`. Override any property via environment
variables (e.g. `CAMUNDA_CLIENT_GRPC_ADDRESS`, `LOAD_TESTER_STARTER_RATE`) or Spring Boot
`--property=value` arguments.

## Effective configuration in the log

At startup, before any bean is created and so before the application waits for the cluster, one
line `Effective config: ...` lists the settings that matter for comparing runs, with the value the
application resolves. The line shows up at the default `LOG_LEVEL`.

Only the settings listed in `EffectiveConfigListener` are read, one by one, with Spring Boot's own
binder. A setting is therefore found however it is spelled (`rest-address`, `restAddress`,
`CAMUNDA_CLIENT_REST_ADDRESS`), a placeholder is resolved, and a setting that is not listed is never
read, so the credential settings are never in the log, whatever their name or value is, unless a
credential is written into a listed setting (see below). The listed settings are the starter,
worker, Optimize and monitoring settings of `load-tester`, and per client (`camunda.client` and
every `camunda.clients.<name>`) its addresses, mode, connection, request and message settings, the
authentication method and every job worker default. Not listed are the credentials of a client
(`auth` apart from its method, `mtls`, `cloud`, `ca-certificate-path`, `cluster-variables`) and of
Optimize (client id, client secret and audience), the deployment settings of a client and the
per-worker overrides (`worker.override`). The settings of a client under `camunda.clients` are
printed only when its name is made of lowercase letters, digits and dashes.

The extra BPMN models given as indexed environment variables (`LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_`,
which Spring Boot cannot bind) are listed as `load-tester.starter.extra-bpmn-models`, read the way the
starter reads them.

A new setting of the load tester or of the client has to be added to the list or marked as not
printed in `EffectiveConfigListenerSettingsTest`, which fails otherwise.

Settings that are not set anywhere do not appear, which is why the HTTP connection pool size of the
Camunda client is set in `application.yaml`. The job poll interval is not: setting it there would
disable its deprecated aliases, which the client library maps to it only when it is not set. It
therefore appears when it is set under its name or under one of its aliases, and not otherwise. The
maximum number of in-flight requests of the starter is derived, so the starter adds it as
`load-tester.starter.max-in-flight-requests`: it is the rate per second for the closed workload
model and ten times that for the open one, and the rate per second is `load-tester.starter.rate`
over `load-tester.starter.rate-duration`.

A value is printed only when it is plain text (letters, digits, spaces and `._/,-`), and is
otherwise `****`, so it cannot hold a line break. The value of an address is printed as scheme, host
and port, with its path shown as `/****` unless it is empty or `/`. It is `****` when it has no
scheme or host, a port above 65535, or an `@` that is not its single user info separator, and so is
a value that cannot be resolved. The entries of a list setting (the extra BPMN models, the tenant ids
and the variables to fetch) are printed separated by commas, so a list with an entry that holds a
comma is `****` as a whole: its entries could not be told apart in the line.

The value of a listed setting is printed as the application resolves it. A credential written into a
listed setting, or a placeholder in it that points at one (`${camunda.client.auth.client-secret}`
or the name of a secret environment variable), is therefore printed too, as nothing tells such a
placeholder from any other. The listed settings are not credentials, so a credential does not
belong in them.

## Camunda clients

The starter uses two clients:

1. The default client (`loaderClient`) only generates load on the cluster.
2. Every read query (data availability checks and read benchmarks) must use the
   `queryCamundaClient` client (`queryClient`), so that queries do not share
   connections or threads with the load.

## Worker completion metrics

`worker_job_completions_total{outcome}` counts completion requests when their future completes;
failures carry an `error` tag. `worker_job_completions_pending` is the number of requests sent
and not yet answered.

## Build docker images for benchmark application

To build the docker images for the load test application, run the following command:

```bash
./mvnw -am -pl load-tests/load-tester package -DskipTests -DskipChecks
./mvnw -pl load-tests/load-tester jib:build -Pstarter
./mvnw -pl load-tests/load-tester jib:build -Pworker
```

## Health probes

Both roles serve `/health/readiness` and `/health/liveness` on port 9600 (no `/actuator` prefix).

- **Readiness (starter):** ready once the cluster topology was retrieved and the benchmark process
  was deployed. The web server, and with it both health endpoints, starts only after that.
- **Readiness (worker):** ready once the cluster topology was retrieved. The topology request
  retries every error, so a pod that cannot authenticate stays not ready.
- **Liveness (starter):** DOWN when no start request succeeded for the larger of 2 minutes and
  twice the interval between two requests. The clock starts once connected. Backpressure answers
  (gRPC `RESOURCE_EXHAUSTED`, HTTP 429) count as success, every other failure does not.
- **Liveness (worker):** none. A worker without jobs cannot be told apart from one without load.

A startup probe on `/health/readiness` restarts a pod that never connects. See
the [`camunda-load-tests`](https://camunda.github.io/camunda-load-tests-helm/)
for the recommended configuration of these probes.
