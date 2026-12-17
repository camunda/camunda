/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class ContainerCpuCapacityTest {

  @TempDir Path root;

  private BigDecimal capacity(final int processors) {
    return ContainerCpuCapacity.effectiveCapacity(
            processors, root.resolve("cgroup"), root.resolve("sys/fs/cgroup"))
        .cpus();
  }

  @Test
  void shouldRespectJvmCapOnCurrentHost() {
    // when
    final var capacity = ContainerCpuCapacity.effectiveCapacity(1);

    // then
    assertThat(capacity.cpus()).isPositive().isLessThanOrEqualTo(BigDecimal.ONE);
  }

  @Test
  void shouldRejectZeroAvailableProcessors() {
    // when / then
    assertThatIllegalArgumentException().isThrownBy(() -> capacity(0));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0::/", "4:memory:/docker/abc"})
  void shouldUseFractionalCgroupV2QuotaAtRoot(final String membership) throws IOException {
    // given a 1.5 CPU quota that Runtime.availableProcessors() would round up to 2
    Files.writeString(root.resolve("cgroup"), membership);
    writeV2(root.resolve("sys/fs/cgroup"), "150000 100000");

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("1.5");
  }

  @Test
  void shouldReadCgroupV2PathFromProcSelfCgroup() throws IOException {
    // given a host cgroup namespace where the process lives below the cgroup mount root
    Files.writeString(root.resolve("cgroup"), "0::/user.slice/tenant.scope\n");
    writeV2(root.resolve("sys/fs/cgroup/user.slice/tenant.scope"), "250000 100000");

    // when / then
    assertThat(capacity(8)).isEqualByComparingTo("2.5");
  }

  @ParameterizedTest
  @ValueSource(strings = {"cpu,cpuacct", "cpuacct,cpu", "cpu"})
  void shouldUseCgroupV1CpuQuota(final String controllers) throws IOException {
    // given an unrelated hierarchy before the CPU controller
    Files.writeString(
        root.resolve("cgroup"), "3:memory:/other\n4:" + controllers + ":/docker/abc\n");
    writeV1(
        root.resolve("sys/fs/cgroup").resolve(controllers).resolve("docker/abc"), 150000, 100000);

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("1.5");
  }

  @ParameterizedTest
  @ValueSource(strings = {"cpu", "cpu,cpuacct", "cpuacct,cpu"})
  void shouldReadV1RootQuotaWithoutCpuMembership(final String mount) throws IOException {
    // given a zero-period v2 entry must not mask the usable v1 fallback
    Files.writeString(root.resolve("cgroup"), "4:memory:/other");
    writeV2(root.resolve("sys/fs/cgroup"), "150000 0");
    writeV1(root.resolve("sys/fs/cgroup").resolve(mount), 150000, 100000);

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("1.5");
  }

  @ParameterizedTest
  @CsvSource({"max 100000, 1.5", "200000 100000, 1.5", "50000 100000, 0.5"})
  void shouldTakeTightestV2LimitWithinSubtreeMount(final String leaf, final String expected)
      throws IOException {
    // given a process two levels below a bind-mounted hierarchy
    final var mount = mountSubtree("0::/docker/abc/group/leaf", "cgroup2 cgroup rw");
    writeV2(root, "10000 100000");
    writeV2(mount, "150000 100000");
    writeV2(mount.resolve("group"), "100000 50000");
    writeV2(mount.resolve("group/leaf"), leaf);

    // when / then
    assertThat(capacity(4)).isEqualByComparingTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"-1, 1.5", "200000, 1.5", "50000, 0.5"})
  void shouldTakeTightestV1LimitWithinSubtreeMount(final long leaf, final String expected)
      throws IOException {
    // given
    final var mount =
        mountSubtree("4:cpuacct,cpu:/docker/abc/leaf", "cgroup cgroup rw,cpuacct,cpu");
    writeV1(root, 10000, 100000);
    writeV1(mount, 150000, 100000);
    writeV1(mount.resolve("leaf"), leaf, 100000);

    // when / then
    assertThat(capacity(4)).isEqualByComparingTo(expected);
  }

  @Test
  void shouldReadQuotaAtMountPointWhenMembershipEqualsMountRoot() throws IOException {
    // given
    final var mount = root.resolve("cpu");
    Files.writeString(root.resolve("cgroup"), "0::/docker/abc");
    Files.writeString(
        root.resolve("mountinfo"),
        "36 25 0:32 /docker/abc "
            + mount.toString().replace(" ", "\\040")
            + " rw shared:1 - cgroup2 cgroup rw");
    writeV2(mount, "150000 100000");

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("1.5");
  }

  @Test
  void shouldNotReadConventionalQuotaWhenCpuMountDoesNotMatchMembership() throws IOException {
    // given mountinfo lists a CPU mount for another subtree, while the conventional path has a
    // quota from an unrelated cgroup
    final var mount = root.resolve("cpu");
    Files.writeString(root.resolve("cgroup"), "0::/docker/abc\n");
    Files.writeString(
        root.resolve("mountinfo"),
        "36 25 0:32 /docker/other "
            + mount.toString().replace(" ", "\\040")
            + " rw shared:1 - cgroup2 cgroup rw");
    writeV2(root.resolve("sys/fs/cgroup"), "150000 100000");

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("2");
  }

  @ParameterizedTest
  @ValueSource(strings = {"400000 100000", "max 100000", "invalid", "invalid 100000"})
  void shouldKeepJvmLimitForLargerUnlimitedOrInvalidQuota(final String quota) throws IOException {
    // given
    Files.writeString(root.resolve("cgroup"), "0::/\n");
    writeV2(root.resolve("sys/fs/cgroup"), quota);

    // when / then
    assertThat(capacity(2)).isEqualByComparingTo("2");
  }

  @Test
  void shouldFallBackToJvmProcessorsWhenCgroupFilesAreUnavailable() {
    // when / then
    assertThat(capacity(4)).isEqualByComparingTo("4");
  }

  @ParameterizedTest
  @CsvSource({"-1, 100000", "0, 100000", "150000, 0"})
  void shouldIgnoreUnlimitedOrInvalidCgroupV1Quota(final long quota, final long period)
      throws IOException {
    // given
    Files.writeString(root.resolve("cgroup"), "4:cpu:/docker/abc\n");
    writeV1(root.resolve("sys/fs/cgroup/cpu/docker/abc"), quota, period);

    // when / then
    assertThat(capacity(4)).isEqualByComparingTo("4");
  }

  private Path mountSubtree(final String membership, final String controller) throws IOException {
    final var mount = root.resolve("cpu mount");
    Files.writeString(root.resolve("cgroup"), membership);
    Files.writeString(
        root.resolve("mountinfo"),
        "36 25 0:32 /docker/abc "
            + mount.toString().replace(" ", "\\040")
            + " rw - "
            + controller
            + "\n");
    return mount;
  }

  private static void writeV2(final Path dir, final String limit) throws IOException {
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("cpu.max"), limit + "\n");
  }

  private static void writeV1(final Path dir, final long quota, final long period)
      throws IOException {
    Files.createDirectories(dir);
    Files.writeString(dir.resolve("cpu.cfs_quota_us"), quota + "\n");
    Files.writeString(dir.resolve("cpu.cfs_period_us"), period + "\n");
  }
}
