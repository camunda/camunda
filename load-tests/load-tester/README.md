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
line `Effective config: ...` lists the settings of the application with the value it resolves. The
line shows up at the default `LOG_LEVEL`.

The properties of the load tester (`load-tester`) and of the client (`camunda.client`) are bound the
way the application binds them, and every setting of the bound objects is printed, set or not, so
a new setting needs no change to the listener. A setting is printed once, under its name in kebab
case, whichever way it is set: placeholders are resolved, and the legacy names of the client,
camel case names and environment variables give the value the application uses. The settings that
the application derives are printed too, such as `load-tester.starter.max-in-flight-requests`: the
rate per second (`load-tester.starter.rate` over `load-tester.starter.rate-duration`) for the closed
workload model and ten times that for the open one. In the starter the settings of
`load-tester.worker` are left out, and in the worker those of `load-tester.starter`.

The settings of a named client (`camunda.clients.<name>`) are printed when they differ from the
shared `camunda.client` ones, next to `camunda.clients.<name>.primary`. A shared setting that a named
client clears, such as a blank `physical-tenant-id`, is printed as `<unset>` for that client, so it
is not taken for an inherited one. A setting that differs only in a part that is not printed, such as
the path of an address, is printed all the same, so it shows the same text as the shared one. The
`physical-tenant-id` is printed as the application uses it: trimmed, and not at all when it is blank.

What a named client prints are its resolved settings, and the client library does not use all of them.
The job worker defaults and overrides of the `@JobWorker` methods, which is how the worker of the load
tester is defined, are always those of the shared `camunda.client.worker`, and when only one client is
configured its executor is the shared one, sized by `camunda.client.execution-threads`. So for these
settings the lines of the shared client show what runs, and those of a named client may not.

The worker settings are defaults, and a value set on the `@JobWorker` annotation wins over them. The
worker of the load tester sets `autoComplete = false`, so the line `auto-complete=true` of the
defaults is printed while the worker completes its jobs itself.

A setting that nothing reads is not printed, so a misspelled name does not show up: the property is
not printed because the application ignores it.

What is printed is decided by `SettingsWalker`, by the type of a setting, never by its value:

- Only settings of a plain type are printed: text, numbers, booleans, enums, durations, sizes, URIs
  and lists of these. A map of text, for example, is not.
- Every section of the load tester is printed. Of the sections of the client only `worker` is, so a
  credential section that a release of the client adds is not printed until somebody lists it in
  `CLIENT_SECTIONS`. The other sections are `auth`, `mtls`, `cloud`, `cluster-variables` and
  `deployment`; of these only `auth.method` is printed.
- A setting of the client that holds free text (text, an address or a list of these) is printed
  only when it is in `CLIENT_TEXT_SETTINGS`. The client is not part of the load tester, so a text
  setting that a release of it adds is not printed until somebody lists it. This is why the
  `ca-certificate-path` is not printed. Settings of the client of any other type, such as numbers,
  durations and booleans, are printed without being listed.
- The settings in `HIDDEN_SETTINGS` are not printed: the `client-id`, `client-secret` and
  `audience` of Optimize, which sit in a section that is printed.

A credential that is added to a setting of the load tester that holds free text is printed, as
nothing here tells a credential from any other setting.
`EffectiveConfigListenerCredentialsTest` reads the settings from the properties classes to catch
it before it is released. It fails when a free text setting of the load tester is printed that is
not in its list: hide the setting in `HIDDEN_SETTINGS` then, or add it to the list if it cannot hold
a credential. It also fails when a setting of the client is printed or not printed that nobody
decided about, when a section of the client is added, and when a setting whose name looks like a
credential is printed.

A value is printed only when it is plain text (letters, digits, spaces and `._/,<>-`), and is
otherwise `****`, so it cannot hold a line break. The value of an address, a setting whose name
ends in `address`, `url`, `uri` or `endpoint`, or of any value that is not plain text, is printed as
scheme, host and port, with its path shown as `/****` unless it is empty or `/`. It is `****` when it
has no scheme or host, a port above 65535, or an `@` that is not its single user info separator, and
so is a value that cannot be resolved. A list is printed with its entries separated by commas, so a
list with an entry that holds a comma is `****` as a whole: its entries could not be told apart in
the line. The entries of the line are separated by a comma and a space, so a value that holds that
pair is `****` too. Durations are printed in their largest whole unit (`90s`, `2h`), or in ISO form
(`PT0.0015S`) when they have a fraction of a millisecond, and enums as they are configured
(`self-managed`). The client and the load tester cut some durations to whole milliseconds, so
these are printed as cut: `camunda.client.connect-timeout=PT0.0005S` is `0ms`, which disables the
timeout. They are, of the client, `keep-alive`, `connect-timeout`, `message-time-to-live`,
`request-timeout` and `request-timeout-offset`, and of a worker, in the defaults and in each
override, `poll-interval`, `request-timeout`, `stream-timeout` and `retry-backoff`. Of the load
tester they are `monitor-data-availability-interval`, `worker.completion-delay`,
`optimize.initial-delay` and `optimize.evaluation-interval`. The `timeout` and
`stream-inactivity-timeout` of a worker, the `starter.rate-duration` and the timeouts of the starter
and of the Optimize requests are not cut, as they are used with their full duration. The name of a
worker override that is not made of letters, digits, dots, dashes and underscores is printed as
`****`, `****2`, `****3` and so on, in the order of the
names, the shared client first and then the named clients by name. Two names never get the same key,
and a name gets the same key in every client, so that an inherited override is not taken for an
overridden one. The numbers can differ between two runs whose overrides differ.

The value of a printed setting is the value the application resolves. A credential written into a
setting that is printed, or a placeholder in it that points at one (`${camunda.client.auth.client-secret}`
or the name of a secret environment variable), is therefore printed too, as nothing tells such a
placeholder from any other. A credential does not belong in such a setting.

A value that cannot be bound to its setting (`load-tester.starter.rate=fast`) stops the line, and
a warning with the type of the error, never its message, is logged instead: the application fails
with the same error when it binds the setting.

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
