---
name: container-tests
description: Use when a test needs Docker, Testcontainers, or the Camunda container image.
---

# Tests with Docker

Docker in a test is the exception, not the default. Container tests are slow, need a Docker or
Podman daemon, hide the code under test behind an image, and are the first to turn flaky in CI.
Almost every test can avoid them. General test conventions: `docs/testing.md`.

## Use a container only when the test is about the container, or about a version this checkout cannot build

Justified:

- **The image itself** — `camunda.Dockerfile`, the entrypoint, baked-in config, or the
  distribution as users run it.
- **A different version of the code** — update and rolling-update tests, where the old broker or
  gateway cannot be built from this checkout (e.g. `zeebe/qa/update-tests`).
- **A different binary or OS** that genuinely cannot run in the test JVM.

Not justified:

- The current engine, broker, gateway, or any other code in this repo — run it in-process. That
  is what `it` is for.
- A dependency you can run embedded or replace with a fake (H2 instead of a database container).
- Convenience. "It was easier to `docker run` it" is not a reason.

**Always ask the user before creating a container test. Do not create one without their explicit
acknowledgement.** Explain why the in-process alternatives do not work. Every container test is a
cost the team pays on every CI run.

## If you must: tag it and wire it

- Tag the class `@Tag("container")`.
- Put it in a module that applies `buildlogic.docker-image-test-conventions` (`schema-manager`,
  `qa/testcontainer`, `qa/acceptance-tests`, `zeebe/qa/integration-tests`, `zeebe/qa/update-tests`,
  and `dist`). In any other module the tag is not excluded from normal runs — wire the module
  before adding the test.
- Read the image from `CAMUNDA_TEST_DOCKER_IMAGE` (or the `camunda.docker.test.image` property in
  `dist`); never hardcode a tag.
- Start one container per class (static), and stop it in teardown so it also stops on failure.

## Running them

### Gradle

`dockerIt` runs the `@Tag("container")` tests of a module; `test`, `it`, and `check` exclude them.
It builds the image (`:camunda-zeebe:buildDockerImage`) from the distribution and reruns when the
image id changes. `-Pdocker.skipBuild=true` uses an existing `-Pdocker.image` instead,
`-Pdocker.base=public` avoids the Minimus base image, `-Pcontainer.cli=podman` forces podman.

```bash
./gradlew :camunda-schema-manager:dockerIt -Pskip.fe.build=true -Pdocker.base=public
./gradlew :camunda-schema-manager:dockerIt -Pdocker.skipBuild=true -Pdocker.image=camunda/camunda:current-test
```

### Maven

Maven has no `dockerIt` and no image task: the `@Tag("container")` tests run in the normal
`it`/`verify` lifecycle, so build the image first and point `CAMUNDA_TEST_DOCKER_IMAGE` at it
(`./gradlew buildDockerImage`, or `docker build -f camunda.Dockerfile`). The `dist` `*DockerIT`
classes are opt-in. Without Docker, skip the tag with `-DexcludedGroups=container`, which replaces
the default excluded groups. Dependencies must already be installed; see `maven-run-build`.

```bash
export CAMUNDA_TEST_DOCKER_IMAGE=camunda/camunda:current-test
./mvnw verify -pl qa/testcontainer -DskipUTs -DskipChecks
./mvnw verify -pl dist -DskipUTs -DskipChecks -Dit.test='*DockerIT' \
  -Dcamunda.docker.test.enabled=true -Dcamunda.docker.test.image=camunda/camunda:current-test
./mvnw verify -pl qa/testcontainer -DskipUTs -DskipChecks -DexcludedGroups=container
```
