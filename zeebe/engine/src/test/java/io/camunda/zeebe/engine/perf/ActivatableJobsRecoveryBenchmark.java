/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.perf;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.AccessMetricsConfiguration.Kind;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.DbTenantAwareKey;
import io.camunda.zeebe.db.impl.DbTenantAwareKey.PlacementType;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import io.camunda.zeebe.db.impl.rocksdb.transaction.ZeebeTransactionDb;
import io.camunda.zeebe.engine.state.instance.DbJobState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.jmh.JMHTestCase;
import io.camunda.zeebe.test.util.junit.JMHTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

@Warmup(iterations = 0)
@Measurement(iterations = 6)
@Fork(
    value = 1,
    jvmArgs = {"-Xmx4g", "-Xms4g", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED"})
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
public class ActivatableJobsRecoveryBenchmark {

  private static final String TENANT = TenantOwned.DEFAULT_TENANT_IDENTIFIER;
  private static final int FILL_CHUNK_SIZE = 10_000;

  @Param({"0", "1000000", "5000000"})
  private int backlog;

  @Param({"0", "50"})
  private int deprecatedPercent;

  @Param({"false", "true"})
  private boolean coldCache;

  private Path root;
  private Path masterDir;
  private ZeebeTransactionDb<ZbColumnFamilies> copyDb;
  private DbJobState copyJobState;
  private Path copyDir;

  @Setup(Level.Trial)
  public void fillMaster() throws Exception {
    root =
        Path.of(
            System.getProperty("user.home"),
            ".cache",
            "activatable-recovery-bench",
            UUID.randomUUID().toString());
    assertThat(root.startsWith(Path.of("/tmp"))).isFalse();
    Files.createDirectories(root);

    masterDir = root.resolve("master");
    final var master = openDb(masterDir);
    try {
      final TransactionContext context = master.createContext();
      final var jobState = new DbJobState(master, context);

      final var deprecatedJobKey = new DbLong();
      final var deprecatedFkJob = new DbForeignKey<>(deprecatedJobKey, ZbColumnFamilies.JOBS);
      final var deprecatedType = new DbString();
      final var deprecatedTenant = new DbString();
      final var deprecatedKey =
          new DbTenantAwareKey<>(
              deprecatedTenant,
              new DbCompositeKey<>(deprecatedType, deprecatedFkJob),
              PlacementType.SUFFIX);
      final var deprecatedActivatable =
          master.createColumnFamily(
              ZbColumnFamilies.JOB_ACTIVATABLE, context, deprecatedKey, DbNil.INSTANCE);

      for (int from = 1; from <= backlog; from += FILL_CHUNK_SIZE) {
        final int start = from;
        final int end = Math.min(from + FILL_CHUNK_SIZE - 1, backlog);
        context.runInTransaction(
            () -> {
              for (int key = start; key <= end; key++) {
                final String type = "io.camunda:http-json:" + (key % 10);
                if (key % 100 < deprecatedPercent) {
                  deprecatedJobKey.wrapLong(key);
                  deprecatedType.wrapString(type);
                  deprecatedTenant.wrapString(TENANT);
                  deprecatedActivatable.upsert(deprecatedKey, DbNil.INSTANCE);
                } else {
                  jobState.makeJobActivatableByPriority(wrapString(type), key, TENANT, 0);
                }
              }
            });
      }

      assertThat(jobState.countActivatableJobs()).isEqualTo(backlog);
      master.flush();
      master.compactAll();
    } finally {
      master.close();
    }
  }

  @Setup(Level.Iteration)
  public void openCopy() throws Exception {
    copyDir = root.resolve("copy");
    copyTree(masterDir, copyDir);
    copyDb = openDb(copyDir);
    copyJobState = new DbJobState(copyDb, copyDb.createContext());
    if (coldCache) {
      evictPageCache(copyDir);
    }
  }

  @Benchmark
  public long measureCount() {
    return copyJobState.countActivatableJobs();
  }

  @TearDown(Level.Iteration)
  public void closeCopy() throws Exception {
    try {
      copyDb.close();
    } finally {
      deleteTree(copyDir);
    }
  }

  @TearDown(Level.Trial)
  public void deleteRoot() throws IOException {
    deleteTree(root);
  }

  @JMHTest("measureCount")
  void shouldMeasureCountWith0Backlog(final JMHTestCase testCase) {
    testCase
        .withOptions(
            o ->
                o.param("backlog", "0").param("deprecatedPercent", "0").param("coldCache", "false"))
        .run();
  }

  @JMHTest("measureCount")
  void shouldMeasureCountWith1mBacklogWarm(final JMHTestCase testCase) {
    testCase
        .withOptions(
            o ->
                o.param("backlog", "1000000")
                    .param("deprecatedPercent", "0")
                    .param("coldCache", "false"))
        .run();
  }

  @JMHTest("measureCount")
  void shouldMeasureCountWith1mBacklogCold(final JMHTestCase testCase) {
    testCase
        .withOptions(
            o ->
                o.param("backlog", "1000000")
                    .param("deprecatedPercent", "0")
                    .param("coldCache", "true"))
        .run();
  }

  @JMHTest("measureCount")
  void shouldMeasureCountWith5mBacklogWarm(final JMHTestCase testCase) {
    testCase
        .withOptions(
            o ->
                o.param("backlog", "5000000")
                    .param("deprecatedPercent", "0")
                    .param("coldCache", "false"))
        .run();
  }

  @JMHTest("measureCount")
  void shouldMeasureCountWith5mBacklogCold(final JMHTestCase testCase) {
    testCase
        .withOptions(
            o ->
                o.param("backlog", "5000000")
                    .param("deprecatedPercent", "0")
                    .param("coldCache", "true"))
        .run();
  }

  private static ZeebeTransactionDb<ZbColumnFamilies> openDb(final Path dir) {
    return new ZeebeRocksDbFactory<ZbColumnFamilies>(
            new RocksDbConfiguration(),
            new ConsistencyChecksSettings(false, false),
            new AccessMetricsConfiguration(Kind.NONE),
            SimpleMeterRegistry::new)
        .createDb(dir.toFile());
  }

  private static void copyTree(final Path source, final Path target) throws IOException {
    Files.createDirectories(target);
    try (final var paths = Files.walk(source)) {
      for (final Path path : paths.toList()) {
        final Path destination = target.resolve(source.relativize(path));
        if (Files.isDirectory(path)) {
          Files.createDirectories(destination);
        } else {
          Files.copy(path, destination);
        }
      }
    }
  }

  private static void deleteTree(final Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (final var paths = Files.walk(dir)) {
      for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  private static void evictPageCache(final Path dir) throws IOException, InterruptedException {
    run("sync");
    run("vmtouch", "-e", dir.toString());
  }

  private static void run(final String... command) throws IOException, InterruptedException {
    final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    final String output = new String(process.getInputStream().readAllBytes());
    if (process.waitFor() != 0) {
      throw new IllegalStateException(
          "Command " + String.join(" ", command) + " failed: " + output);
    }
  }
}
