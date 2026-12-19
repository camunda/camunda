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
line `Effective config: ...` lists the settings that are set, with the value the application
resolves. The line shows up at the default `LOG_LEVEL`.

Every setting that is set under `load-tester`, `camunda.client` or `camunda.clients.<name>` is
printed, so a new setting needs no change to the listener. Each is read with Spring Boot's own
binder, so a placeholder is resolved and a setting set by several spellings (`rest-address` in
`application.yaml` and `CAMUNDA_CLIENT_REST_ADDRESS`) is printed once, with the value the application
uses, under the name with the fewest parts: a dashed name when a property source has one. A setting
that is set only by an environment variable or in camel case is printed under that name read as
words, like `camunda.client.grpc.address` or `camunda.client.restaddress` (only the `load-tester`
prefix is always printed as such). A name with a character
other than lowercase letters, digits, dots and dashes is not printed.

The settings in the sections that hold credentials are never read: `auth` apart from its method,
`mtls`, `cloud`, `identity`, `cluster-variables`, `ca-certificate-path` and `deployment`, and any
setting called `client-id`, `client-secret`, `audience` or `scope`, such as the credentials of
Optimize. A section is found from the elements of the name without the characters that binding
ignores, so `cluster-variables`, `CLUSTER_VARIABLES` and `clusterVariables` are the same section.

A credential that a release of the client or the load tester adds under a new name is printed, as
nothing here tells a credential from any other setting by its name. `EffectiveConfigListenerCredentialsTest`
sets every setting of the client, by its name and by its legacy names, and of the load tester, and
fails when one whose name looks like a credential is printed: hide it in `HIDDEN_SECTIONS` then.

The extra BPMN models given as indexed environment variables (`LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_`,
which Spring Boot cannot bind) are listed as `load-tester.starter.extra-bpmn-models`, read the way the
starter reads them.

Settings that are not set anywhere do not appear, which is why the HTTP connection pool size of the
Camunda client is set in `application.yaml`. The job poll interval is not: setting it there would
disable its deprecated aliases, which the client library maps to it only when it is not set. It
therefore appears when it is set under its name or under one of its aliases, and not otherwise. The
maximum number of in-flight requests of the starter is derived, so the starter adds it as
`load-tester.starter.max-in-flight-requests`: it is the rate per second for the closed workload
model and ten times that for the open one, and the rate per second is `load-tester.starter.rate`
over `load-tester.starter.rate-duration`.

A value is printed only when it is plain text (letters, digits, spaces and `._/,-`), and is
otherwise `****`, so it cannot hold a line break. The value of an address, a setting whose name
ends in `address`, `url`, `uri` or `endpoint`, or of any value that is not plain text, is printed as
scheme, host and port, with its path shown as `/****` unless it is empty or `/`. It is `****` when it
has no scheme or host, a port above 65535, or an `@` that is not its single user info separator, and
so is a value that cannot be resolved. The entries of a list that is set one entry per property are
printed separated by commas, so a list with an entry that holds a comma is `****` as a whole: its
entries could not be told apart in the line. A list that is set as one comma separated value is
printed as it is.

The value of a printed setting is the value the application resolves. A credential written into a
setting that is printed, or a placeholder in it that points at one (`${camunda.client.auth.client-secret}`
or the name of a secret environment variable), is therefore printed too, as nothing tells such a
placeholder from any other. A credential does not belong in such a setting.

## Camunda clients

The starter uses two clients:

1. The default client (`loaderClient`) only generates load on the cluster.
2. Every read query (data availability checks and read benchmarks) must use the
   `queryCamundaClient` client (`queryClient`), so that queries do not share
   connections or threads with the load.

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
