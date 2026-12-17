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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ContainerCpuCapacityTest {

  @Test
  void shouldUseFractionalCgroupV2QuotaBelowRoundedJvmProcessors(@TempDir final Path root)
      throws IOException {
    // given a 1.5 CPU quota that Runtime.availableProcessors() would round up to 2
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    Files.writeString(proc, "0::/\n");
    Files.createDirectories(cgroup);
    Files.writeString(cgroup.resolve("cpu.max"), "150000 100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(2, proc, cgroup)).isEqualByComparingTo("1.5");
  }

  @Test
  void shouldReadCgroupV2PathFromProcSelfCgroup(@TempDir final Path root) throws IOException {
    // given a host cgroup namespace where the process lives below the cgroup mount root
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    final var processCgroup = cgroup.resolve("user.slice/tenant.scope");
    Files.writeString(proc, "0::/user.slice/tenant.scope\n");
    Files.createDirectories(processCgroup);
    Files.writeString(processCgroup.resolve("cpu.max"), "250000 100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(8, proc, cgroup)).isEqualByComparingTo("2.5");
  }

  @Test
  void shouldUseCgroupV1CpuQuota(@TempDir final Path root) throws IOException {
    // given a cgroup v1 container with a fractional CPU quota
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    final var processCgroup = cgroup.resolve("cpu,cpuacct/docker/abc");
    Files.writeString(proc, "4:cpu,cpuacct:/docker/abc\n");
    Files.createDirectories(processCgroup);
    Files.writeString(processCgroup.resolve("cpu.cfs_quota_us"), "150000\n");
    Files.writeString(processCgroup.resolve("cpu.cfs_period_us"), "100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(2, proc, cgroup)).isEqualByComparingTo("1.5");
  }

  @Test
  void shouldCapQuotaAtJvmAvailableProcessors(@TempDir final Path root) throws IOException {
    // given a quota larger than the CPUs visible to the JVM, for example via a cpuset or override
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    Files.writeString(proc, "0::/\n");
    Files.createDirectories(cgroup);
    Files.writeString(cgroup.resolve("cpu.max"), "400000 100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(2, proc, cgroup)).isEqualByComparingTo("2");
  }

  @Test
  void shouldFallBackToJvmProcessorsWhenCgroupIsUnlimited(@TempDir final Path root)
      throws IOException {
    // given an unlimited cgroup v2 quota
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    Files.writeString(proc, "0::/\n");
    Files.createDirectories(cgroup);
    Files.writeString(cgroup.resolve("cpu.max"), "max 100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(4, proc, cgroup)).isEqualByComparingTo("4");
  }

  @Test
  void shouldFallBackToJvmProcessorsWhenCgroupFilesAreUnavailable(@TempDir final Path root) {
    // given a non-Linux host or a rootless container without readable cgroup files
    final var proc = root.resolve("missing-cgroup");
    final var cgroup = root.resolve("missing-sys/fs/cgroup");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(4, proc, cgroup)).isEqualByComparingTo("4");
  }

  @Test
  void shouldIgnoreUnlimitedCgroupV1Quota(@TempDir final Path root) throws IOException {
    // given a cgroup v1 container without a quota
    final var proc = root.resolve("cgroup");
    final var cgroup = root.resolve("sys/fs/cgroup");
    final var processCgroup = cgroup.resolve("cpu/docker/abc");
    Files.writeString(proc, "4:cpu:/docker/abc\n");
    Files.createDirectories(processCgroup);
    Files.writeString(processCgroup.resolve("cpu.cfs_quota_us"), "-1\n");
    Files.writeString(processCgroup.resolve("cpu.cfs_period_us"), "100000\n");

    // when / then
    assertThat(ContainerCpuCapacity.effectiveCapacity(4, proc, cgroup)).isEqualByComparingTo("4");
  }
}
