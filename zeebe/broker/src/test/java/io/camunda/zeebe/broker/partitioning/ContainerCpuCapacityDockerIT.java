/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.DockerImageName;

/**
 * Verifies that a fractional container CPU limit is read from the real cgroup filesystem. The image
 * is built before this test by the Gradle {@code dockerIt} task or the Maven {@code
 * pre-integration-test} phase, and skipped when the test itself runs inside a container.
 */
@Tag("container")
final class ContainerCpuCapacityDockerIT {
  private static final String IMAGE = "localhost/camunda-container-cpu-test:current";

  @Test
  void shouldReadFractionalCpuQuotaInNonRootContainer() {
    Assumptions.assumeFalse(
        isRunningInContainer(), "Skipping: the test is already running inside a container");
    Assumptions.assumeTrue(
        isDockerAvailable(), "Skipping: no working Docker or Podman runtime is available");

    assertCapacity("1.5", "2", "1.5");
    assertCapacity("0.5", "1", "0.5");
  }

  private static void assertCapacity(
      final String cpus, final String expectedProcessors, final String expectedCapacity) {
    final long nanoCpus = Math.round(Double.parseDouble(cpus) * 1_000_000_000d);
    try (final var container =
        new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withImagePullPolicy(image -> false)
            .withCreateContainerCmdModifier(
                cmd -> {
                  cmd.withUser("1000:1000");
                  Objects.requireNonNull(cmd.getHostConfig()).withNanoCPUs(nanoCpus);
                })
            .withStartupCheckStrategy(
                new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(1)))) {
      container.start();
      assertThat(container.getLogs())
          .contains(
              "availableProcessors=" + expectedProcessors, "effectiveCapacity=" + expectedCapacity);
    }
  }

  private static boolean isDockerAvailable() {
    try {
      return DockerClientFactory.instance().isDockerAvailable();
    } catch (final RuntimeException e) {
      return false;
    }
  }

  private static boolean isRunningInContainer() {
    if (Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"))) {
      return true;
    }
    if (isSet(System.getenv("container")) || isSet(System.getenv("KUBERNETES_SERVICE_HOST"))) {
      return true;
    }
    try {
      final var cgroup = Files.readString(Path.of("/proc/1/cgroup"));
      return cgroup.contains("docker")
          || cgroup.contains("kubepods")
          || cgroup.contains("containerd")
          || cgroup.contains("podman")
          || cgroup.contains("libpod");
    } catch (final IOException e) {
      return false;
    }
  }

  private static boolean isSet(final String value) {
    return value != null && !value.isBlank();
  }
}
