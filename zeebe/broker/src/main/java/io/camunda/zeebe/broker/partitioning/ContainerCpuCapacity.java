/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Effective CPU capacity for the broker. The JVM rounds a fractional container CPU quota up in
 * {@link Runtime#availableProcessors()}, so read the cgroup quota directly when the container
 * exposes it. Falls back to the JVM count on non-Linux hosts and when the files are unavailable,
 * for example in a rootless container without a readable cgroup mount.
 */
final class ContainerCpuCapacity {
  private static final Path PROC_SELF_CGROUP = Path.of("/proc/self/cgroup");
  private static final Path CGROUP_ROOT = Path.of("/sys/fs/cgroup");
  private static final List<String> CGROUP_V1_CPU_MOUNTS =
      List.of("cpu,cpuacct", "cpu", "cpuacct,cpu");

  private ContainerCpuCapacity() {}

  static BigDecimal effectiveCapacity(final int availableProcessors) {
    return effectiveCapacity(availableProcessors, PROC_SELF_CGROUP, CGROUP_ROOT);
  }

  static BigDecimal effectiveCapacity(
      final int availableProcessors, final Path procSelfCgroup, final Path cgroupRoot) {
    if (availableProcessors <= 0) {
      throw new IllegalArgumentException(
          "Expected availableProcessors > 0, but was " + availableProcessors);
    }
    final var jvmCapacity = BigDecimal.valueOf(availableProcessors);
    return readCpuQuota(procSelfCgroup, cgroupRoot)
        .map(quota -> quota.min(jvmCapacity))
        .orElse(jvmCapacity);
  }

  private static Optional<BigDecimal> readCpuQuota(
      final Path procSelfCgroup, final Path cgroupRoot) {
    try {
      for (final var line : Files.readAllLines(procSelfCgroup, StandardCharsets.UTF_8)) {
        final var parts = line.split(":", 3);
        if (parts.length != 3) {
          continue;
        }
        final var hierarchy = parts[0];
        final var controllers = parts[1];
        final var cgroupPath = parts[2];
        if ("0".equals(hierarchy) && controllers.isEmpty()) {
          return readCgroupV2Quota(resolveCgroupPath(cgroupRoot, cgroupPath));
        }
        if (containsCpuController(controllers)) {
          for (final var mount : CGROUP_V1_CPU_MOUNTS) {
            final var quota =
                readCgroupV1Quota(resolveCgroupPath(cgroupRoot.resolve(mount), cgroupPath));
            if (quota.isPresent()) {
              return quota;
            }
          }
          return Optional.empty();
        }
      }
    } catch (final IOException | SecurityException ignored) {
      // Fall through to the root files; non-Linux hosts have neither.
    }

    return readCgroupV2Quota(cgroupRoot)
        .or(() -> readCgroupV1Quota(cgroupRoot.resolve("cpu,cpuacct")))
        .or(() -> readCgroupV1Quota(cgroupRoot.resolve("cpu")));
  }

  private static boolean containsCpuController(final String controllers) {
    for (final var controller : controllers.split(",")) {
      if ("cpu".equals(controller)) {
        return true;
      }
    }
    return false;
  }

  private static Path resolveCgroupPath(final Path root, final String cgroupPath) {
    final var relative = cgroupPath.startsWith("/") ? cgroupPath.substring(1) : cgroupPath;
    return root.resolve(relative);
  }

  private static Optional<BigDecimal> readCgroupV2Quota(final Path cgroupDir) {
    try {
      final var parts =
          Files.readString(cgroupDir.resolve("cpu.max"), StandardCharsets.UTF_8)
              .trim()
              .split("\\s+");
      if (parts.length != 2 || "max".equals(parts[0])) {
        return Optional.empty();
      }
      return quotaCpus(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
    } catch (final IOException | SecurityException | NumberFormatException ignored) {
      return Optional.empty();
    }
  }

  private static Optional<BigDecimal> readCgroupV1Quota(final Path cgroupDir) {
    try {
      final var quota =
          Long.parseLong(
              Files.readString(cgroupDir.resolve("cpu.cfs_quota_us"), StandardCharsets.UTF_8)
                  .trim());
      final var period =
          Long.parseLong(
              Files.readString(cgroupDir.resolve("cpu.cfs_period_us"), StandardCharsets.UTF_8)
                  .trim());
      return quotaCpus(quota, period);
    } catch (final IOException | SecurityException | NumberFormatException ignored) {
      return Optional.empty();
    }
  }

  private static Optional<BigDecimal> quotaCpus(final long quota, final long period) {
    if (quota <= 0 || period <= 0) {
      return Optional.empty();
    }
    return Optional.of(
        BigDecimal.valueOf(quota).divide(BigDecimal.valueOf(period), MathContext.DECIMAL128));
  }
}
