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
line `Effective config: ...` lists every property under `camunda.client`, `camunda.clients` and
`load-tester` with the value the application resolves, so runs can be compared. The line shows up
at the default `LOG_LEVEL`.

Properties that are not set anywhere do not appear, which is why the HTTP connection pool size of
the Camunda client is set in `application.yaml`. The job poll interval is not: setting it there
would disable its deprecated aliases, so it only appears when it is set. The maximum number of
in-flight requests of the starter is derived from `load-tester.starter.workload-model` and
`load-tester.starter.rate`, so the starter adds it as `load-tester.starter.max-in-flight-requests`
at the end of the line. Two properties whose names differ only in where
the dots are, like `camunda.clients.ab.c` and `camunda.clients.a.bc`, are listed once.

Every value under the `auth`, `mtls` and `cluster-variables` settings of a client is masked, so a
new credential setting there is masked too. So are the values of other properties whose name
contains `password`, `secret`, `token`, `passphrase`, `credential`, `private-key` or `api-key`. A
name is also checked with only its letters, digits and dots, as Spring Boot ignores every other
character in a part of a name when it binds a property, so `client-se-cret` and `client-se+cret` are
masked like `client-secret`. The name of an environment variable is also checked with its
underscores read as dots, so `CAMUNDA_CLIENT_M+TLS_KEY` is masked like `camunda.client.mtls.key`, and
brackets are read as dots too, so `camunda.client.mtls[key]` and `camunda.client.auth[0]` are masked.
A masked property is listed only up to the part of its name that makes it a credential, as a name
below it can be data, like the name of a cluster variable, so all of `auth` is one entry
`camunda.client.auth=****`. Any other value is printed as it is only when it is plain text. An
address is a value that contains `://` or starts with a scheme like `https:` or with `//`, and every
value of a property whose name ends in `address`, `url`, `uri` or `endpoint`, so a relative value
like `/api/token/abc` is masked as it has no host. An address is printed
without user info, query and fragment, and with its path shown as `/****` unless it is empty or
`/`, as a path can carry a credential. It is masked when it has no host or a port above 65535, and so is an address with an `@` that is not its single user info separator. A value that is
neither plain text nor an address that can be parsed is masked. A control character in a property
name, like a line break, is printed as `?`.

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
