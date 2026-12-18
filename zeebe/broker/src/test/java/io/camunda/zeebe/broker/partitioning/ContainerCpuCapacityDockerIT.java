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
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.MountableFile;

/** Verifies that a fractional CPU limit is read from the container's real cgroup filesystem. */
@Tag("container")
@EnabledIfSystemProperty(named = "camunda.docker.test.enabled", matches = "true")
final class ContainerCpuCapacityDockerIT {
  private static final String CLASSPATH = "/tmp/probe/";

  @Test
  void shouldReadFractionalCpuQuotaInNonRootContainer() {
    Assumptions.assumeFalse(
        isRunningInContainer(), "Skipping: the test is already running inside a container");
    Assumptions.assumeTrue(
        isDockerAvailable(), "Skipping: no working Docker or Podman runtime is available");

    assertCapacity("0.5", "1", "0.5");
  }

  private static void assertCapacity(
      final String cpus, final String expectedProcessors, final String expectedCapacity) {
    final long nanoCpus = Math.round(Double.parseDouble(cpus) * 1_000_000_000d);
    try (final var container =
        new GenericContainer<>("eclipse-temurin:21-jre-noble")
            .withCommand("java", "-cp", CLASSPATH, ContainerCpuCapacityProbe.class.getName())
            .withCreateContainerCmdModifier(
                cmd -> {
                  cmd.withUser("1000:1000");
                  Objects.requireNonNull(cmd.getHostConfig()).withNanoCPUs(nanoCpus);
                })
            .withStartupCheckStrategy(
                new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(1)))) {
      for (final var type :
          new Class<?>[] {ContainerCpuCapacity.class, ContainerCpuCapacityProbe.class}) {
        final var resource = type.getName().replace('.', '/') + ".class";
        container.withCopyFileToContainer(
            MountableFile.forClasspathResource(resource), CLASSPATH + resource);
      }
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
