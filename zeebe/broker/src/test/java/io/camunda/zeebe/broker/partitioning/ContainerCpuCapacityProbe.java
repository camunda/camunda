/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import java.nio.file.Files;
import java.nio.file.Path;

/** Minimal entrypoint run inside a container by {@link ContainerCpuCapacityDockerIT}. */
public final class ContainerCpuCapacityProbe {
  private ContainerCpuCapacityProbe() {}

  public static void main(final String[] args) {
    System.out.println("availableProcessors=" + Runtime.getRuntime().availableProcessors());
    for (final var path :
        new String[] {
          "/proc/self/cgroup",
          "/sys/fs/cgroup/cpu.max",
          "/sys/fs/cgroup/cpu,cpuacct/cpu.cfs_quota_us",
          "/sys/fs/cgroup/cpu/cpu.cfs_quota_us"
        }) {
      try {
        System.out.println(path + "=" + Files.readString(Path.of(path)).trim());
      } catch (final Exception e) {
        System.out.println(path + " ERROR " + e.getClass().getSimpleName());
      }
    }
    System.out.println(
        "effectiveCapacity="
            + ContainerCpuCapacity.effectiveCapacity(Runtime.getRuntime().availableProcessors())
                .cpus());
  }
}
