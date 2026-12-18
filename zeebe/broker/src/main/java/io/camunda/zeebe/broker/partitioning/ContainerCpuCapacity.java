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
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Effective CPU capacity for the broker. The JVM rounds a fractional container CPU quota up in
 * {@link Runtime#availableProcessors()}, so read the cgroup quota directly when the container
 * exposes it. Falls back to the JVM count on non-Linux hosts and when the files are unavailable,
 * for example in a rootless container without a readable cgroup mount.
 */
record ContainerCpuCapacity(BigDecimal quota, BigDecimal period) {
  private static final Path PROC_SELF_CGROUP = Path.of("/proc/self/cgroup");
  private static final Path CGROUP_ROOT = Path.of("/sys/fs/cgroup");
  private static final List<String> CGROUP_V1_CPU_MOUNTS =
      List.of("cpu,cpuacct", "cpu", "cpuacct,cpu");

  ContainerCpuCapacity(final long quota, final long period) {
    this(BigDecimal.valueOf(quota), BigDecimal.valueOf(period));
  }

  // Divide only for display: rounding a repeating quota before applying the reserve can
  // turn an exact fit into an overcommit.
  BigDecimal cpus() {
    return quota.divide(period, MathContext.DECIMAL128);
  }

  ContainerCpuCapacity usable(final double reservedFraction) {
    return new ContainerCpuCapacity(
        quota.multiply(BigDecimal.ONE.subtract(BigDecimal.valueOf(reservedFraction))), period);
  }

  boolean isExceededBy(final BigDecimal allocated) {
    return allocated.multiply(period).compareTo(quota) > 0;
  }

  private ContainerCpuCapacity min(final ContainerCpuCapacity other) {
    return quota.multiply(other.period).compareTo(other.quota.multiply(period)) <= 0 ? this : other;
  }

  static ContainerCpuCapacity effectiveCapacity(final int availableProcessors) {
    return effectiveCapacity(availableProcessors, PROC_SELF_CGROUP, CGROUP_ROOT);
  }

  static ContainerCpuCapacity effectiveCapacity(
      final int availableProcessors, final Path procSelfCgroup, final Path cgroupRoot) {
    if (availableProcessors <= 0) {
      throw new IllegalArgumentException(
          "Expected availableProcessors > 0, but was " + availableProcessors);
    }
    final var jvmCapacity = new ContainerCpuCapacity(availableProcessors, 1);
    return jvmCapacity
        .capacityFromProcessCgroups(procSelfCgroup, cgroupRoot)
        .orElseGet(() -> jvmCapacity.limitByRootQuota(cgroupRoot));
  }

  private Optional<ContainerCpuCapacity> capacityFromProcessCgroups(
      final Path procSelfCgroup, final Path cgroupRoot) {
    final var mounts = readLines(procSelfCgroup.resolveSibling("mountinfo"));
    ContainerCpuCapacity capacity = this;
    boolean foundHierarchy = false;
    for (final var line : readLines(procSelfCgroup)) {
      final var parts = line.split(":", 3);
      if (parts.length != 3) {
        continue;
      }
      final var hierarchyId = parts[0];
      final var controllers = parts[1];
      final var cgroupPath = parts[2];
      final boolean unified = "0".equals(hierarchyId) && controllers.isEmpty();
      if (!cgroupPath.startsWith("/") || (!unified && !containsCpuController(controllers))) {
        continue;
      }
      try {
        final var path = Path.of(cgroupPath).normalize();
        capacity = readHierarchy(capacity, mounts, cgroupRoot, path, unified);
        foundHierarchy = true;
      } catch (final InvalidPathException ignored) {
        // A malformed proc entry must not prevent broker startup.
      }
    }
    return foundHierarchy ? Optional.of(capacity) : Optional.empty();
  }

  private ContainerCpuCapacity limitByRootQuota(final Path cgroupRoot) {
    return readCgroupV2Quota(cgroupRoot)
        .or(() -> readCgroupV1RootQuota(cgroupRoot))
        .map(this::min)
        .orElse(this);
  }

  private static Optional<ContainerCpuCapacity> readCgroupV1RootQuota(final Path cgroupRoot) {
    for (final var mount : CGROUP_V1_CPU_MOUNTS) {
      final var quota = readCgroupV1Quota(cgroupRoot.resolve(mount));
      if (quota.isPresent()) {
        return quota;
      }
    }
    return Optional.empty();
  }

  private static List<String> readLines(final Path file) {
    try {
      return Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (final IOException | SecurityException ignored) {
      return List.of();
    }
  }

  private static boolean containsCpuController(final String controllers) {
    return List.of(controllers.split(",")).contains("cpu");
  }

  private static ContainerCpuCapacity readHierarchy(
      final ContainerCpuCapacity initial,
      final List<String> mounts,
      final Path cgroupRoot,
      final Path path,
      final boolean unified) {
    ContainerCpuCapacity capacity = initial;
    boolean matched = false;
    boolean cpuMountSeen = false;
    for (final var line : mounts) {
      final var fields = line.split(" ");
      final int separator = fields.length - 4;
      if (separator < 6 || !"-".equals(fields[separator])) {
        continue;
      }
      final var type = fields[separator + 1];
      final boolean cpuMount =
          unified
              ? "cgroup2".equals(type)
              : "cgroup".equals(type) && containsCpuController(fields[separator + 3]);
      if (!cpuMount) {
        continue;
      }
      cpuMountSeen = true;
      // mountinfo field 4 is the hierarchy root visible at the mount point in field 5.
      final var root = mountPath(fields[3]);
      if (path.startsWith(root)) {
        matched = true;
        capacity = capacity.limitByAncestors(mountPath(fields[4]), root.relativize(path), unified);
      }
    }
    if (matched || cpuMountSeen) {
      return capacity;
    }

    // Some runtimes expose the standard controller paths but not mountinfo.
    final var relative = Path.of("/").relativize(path);
    if (unified) {
      return capacity.limitByAncestors(cgroupRoot, relative, true);
    }
    for (final var mount : CGROUP_V1_CPU_MOUNTS) {
      capacity = capacity.limitByAncestors(cgroupRoot.resolve(mount), relative, false);
    }
    return capacity;
  }

  private static Path mountPath(final String field) {
    // mountinfo escapes space, tab, newline and backslash as octal sequences (see proc(5)),
    // so a mount point like "/cpu mount" appears as "/cpu\\040mount" and must be decoded
    // before it can be used as a filesystem path.
    return Path.of(
        field
            .replace("\\040", " ")
            .replace("\\011", "\t")
            .replace("\\012", "\n")
            .replace("\\134", "\\"));
  }

  private ContainerCpuCapacity limitByAncestors(
      final Path mount, final Path relative, final boolean unified) {
    ContainerCpuCapacity capacity = this;
    for (var dir = mount.resolve(relative);
        dir != null && dir.startsWith(mount);
        dir = dir.getParent()) {
      final var limit = unified ? readCgroupV2Quota(dir) : readCgroupV1Quota(dir);
      if (limit.isPresent()) {
        capacity = capacity.min(limit.get());
      }
    }
    return capacity;
  }

  private static Optional<ContainerCpuCapacity> readCgroupV2Quota(final Path cgroupDir) {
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

  private static Optional<ContainerCpuCapacity> readCgroupV1Quota(final Path cgroupDir) {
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

  private static Optional<ContainerCpuCapacity> quotaCpus(final long quota, final long period) {
    if (quota <= 0 || period <= 0) {
      return Optional.empty();
    }
    return Optional.of(new ContainerCpuCapacity(quota, period));
  }
}
