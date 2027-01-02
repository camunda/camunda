/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class SnapshotUploadMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AtomicReference<Instant> now = new AtomicReference<>(Instant.ofEpochMilli(10_000L));
  private final SnapshotUploadMetrics metrics = new SnapshotUploadMetrics(registry, now::get);

  @Test
  void shouldReportOutageState() {
    // given
    final var outage = registry.get("zeebe.backup.snapshot.upload.outage").gauge();
    assertThat(outage.value()).isZero();

    // when / then
    metrics.setOutage(true);
    assertThat(outage.value()).isEqualTo(1.0);

    metrics.setOutage(false);
    assertThat(outage.value()).isZero();
  }

  @Test
  void shouldCountUploadedSnapshotsBytesDurationAndErrors() {
    // when
    metrics.recordUploaded(128L, Duration.ofMillis(25));
    metrics.recordUploaded(0L, Duration.ofMillis(5));
    metrics.recordError();
    metrics.recordError();

    // then
    assertThat(registry.get("zeebe.backup.snapshot.upload.snapshots").counter().count()).isOne();
    assertThat(registry.get("zeebe.backup.snapshot.upload.bytes").counter().count())
        .isEqualTo(128.0);
    final var timer = registry.get("zeebe.backup.snapshot.upload.duration").timer();
    assertThat(timer.count()).isOne();
    assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(25.0);
    assertThat(registry.get("zeebe.backup.snapshot.upload.errors").counter().count())
        .isEqualTo(2.0);
  }

  @Test
  void shouldTrackUploadedAgeFromFirstAttemptUntilNewestArchivedSnapshot() {
    // given
    final var age = registry.get("zeebe.backup.snapshot.uploaded.age.seconds").gauge();
    assertThat(age.value()).isZero();

    // when
    metrics.recordAttemptStarted();
    now.set(now.get().plusSeconds(30));

    // then
    assertThat(age.value()).isEqualTo(30.0);

    // when - a snapshot uploaded 5 seconds earlier is recorded
    metrics.recordNewestUploadedAt(now.get().minusSeconds(5));

    // then
    assertThat(age.value()).isEqualTo(5.0);
  }

  @Test
  void shouldRemoveMetersOnCloseAndReportFreshValuesWhenRecreated() {
    // given
    metrics.setOutage(true);
    metrics.recordError();
    metrics.recordUploaded(100L, Duration.ofMillis(10));
    metrics.recordNewestUploadedAt(now.get());
    metrics.close();

    // then - closed meters are removed from the registry
    assertThat(registry.find("zeebe.backup.snapshot.upload.outage").gauge()).isNull();
    assertThat(registry.find("zeebe.backup.snapshot.upload.errors").counter()).isNull();
    assertThat(registry.find("zeebe.backup.snapshot.upload.snapshots").counter()).isNull();
    assertThat(registry.find("zeebe.backup.snapshot.upload.bytes").counter()).isNull();
    assertThat(registry.find("zeebe.backup.snapshot.upload.duration").timer()).isNull();
    assertThat(registry.find("zeebe.backup.snapshot.uploaded.age.seconds").gauge()).isNull();

    // when
    final var replacement = new SnapshotUploadMetrics(registry, now::get);

    // then
    assertThat(registry.get("zeebe.backup.snapshot.upload.outage").gauge().value()).isZero();
    assertThat(registry.get("zeebe.backup.snapshot.upload.errors").counter().count()).isZero();
    assertThat(registry.get("zeebe.backup.snapshot.upload.snapshots").counter().count()).isZero();
    replacement.close();
  }

  @Test
  void shouldPreserveTagsAndSupportTermRecreationThroughWrappedRegistry() {
    // given
    final var parentRegistry = new SimpleMeterRegistry();
    final var partitionTags = PartitionKeyNames.tags(new PartitionId("default", 3));
    final var term1Registry =
        (CompositeMeterRegistry) MicrometerUtil.wrap(parentRegistry, partitionTags);
    final var term1Metrics = new SnapshotUploadMetrics(term1Registry, now::get);

    // when
    term1Metrics.setOutage(true);

    // then
    final var term1Gauge =
        parentRegistry.get("zeebe.backup.snapshot.upload.outage").tag("partition", "3").gauge();
    assertThat(term1Gauge.value()).isEqualTo(1.0);
    assertThat(term1Gauge.getId().getTags()).containsAll(partitionTags);

    // when - close first term and recreate second term on the same parent registry
    term1Metrics.close();
    MicrometerUtil.close(term1Registry);
    assertThat(parentRegistry.find("zeebe.backup.snapshot.upload.outage").gauge()).isNull();

    final var term2Registry =
        (CompositeMeterRegistry) MicrometerUtil.wrap(parentRegistry, partitionTags);
    final var term2Metrics = new SnapshotUploadMetrics(term2Registry, now::get);

    // then
    final var term2Gauge =
        parentRegistry.get("zeebe.backup.snapshot.upload.outage").tag("partition", "3").gauge();
    assertThat(term2Gauge.value()).isZero();
    assertThat(term2Gauge.getId().getTags()).containsAll(partitionTags);

    term2Metrics.close();
    MicrometerUtil.close(term2Registry);
  }
}
