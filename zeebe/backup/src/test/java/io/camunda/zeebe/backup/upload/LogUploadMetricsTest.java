/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class LogUploadMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AtomicLong clockMillis = new AtomicLong(10_000L);
  private final LogUploadMetrics metrics =
      new LogUploadMetrics(registry, () -> Instant.ofEpochMilli(clockMillis.get()));

  @Test
  void shouldCountErrors() {
    // when
    metrics.recordError();
    metrics.recordError();

    // then
    assertThat(registry.get("zeebe.backup.log.upload.errors").counter().count()).isEqualTo(2.0);
  }

  @Test
  void shouldReportOutageState() {
    // given
    final var outage = registry.get("zeebe.backup.log.upload.outage").gauge();
    assertThat(outage.value()).isZero();

    // when / then
    metrics.setOutage(true);
    assertThat(outage.value()).isEqualTo(1.0);
    assertThat(metrics.isOutage()).isTrue();
    metrics.setOutage(false);
    assertThat(outage.value()).isZero();
    assertThat(metrics.isOutage()).isFalse();
  }

  @Test
  void shouldCountUploadedObjectsAndBytes() {
    // when
    metrics.recordUploaded(100L, OptionalLong.empty());
    metrics.recordUploaded(0L, OptionalLong.of(5_000L));

    // then
    assertThat(registry.get("zeebe.backup.log.upload.objects").counter().count()).isEqualTo(2.0);
    assertThat(registry.get("zeebe.backup.log.upload.bytes").counter().count()).isEqualTo(100.0);
  }

  @Test
  void shouldReportLagAndHeldBytes() {
    // when
    metrics.recordLag(300L, 500L, OptionalLong.of(4_000L));

    // then
    assertThat(registry.get("zeebe.backup.log.upload.lag.bytes").gauge().value()).isEqualTo(300.0);
    assertThat(registry.get("zeebe.backup.log.upload.held.bytes").gauge().value()).isEqualTo(500.0);
    assertThat(registry.get("zeebe.backup.log.upload.lag.seconds").gauge().value()).isEqualTo(6.0);
  }

  @Test
  void shouldReportNoLagSecondsOnceCaughtUp() {
    // given
    metrics.recordLag(300L, 500L, OptionalLong.of(4_000L));

    // when
    metrics.recordLag(0L, 0L, OptionalLong.of(4_000L));
    clockMillis.addAndGet(60_000L);

    // then
    assertThat(registry.get("zeebe.backup.log.upload.lag.bytes").gauge().value()).isZero();
    assertThat(registry.get("zeebe.backup.log.upload.held.bytes").gauge().value()).isZero();
    assertThat(registry.get("zeebe.backup.log.upload.lag.seconds").gauge().value()).isZero();
  }

  @Test
  void shouldReportValuesOfNewInstanceAfterClosingPreviousOneOnSameRegistry() {
    // given
    metrics.recordLag(300L, 500L, OptionalLong.of(4_000L));
    metrics.setOutage(true);
    metrics.recordError();
    metrics.close();

    // when
    final var replacement =
        new LogUploadMetrics(registry, () -> Instant.ofEpochMilli(clockMillis.get()));
    replacement.recordLag(700L, 900L, OptionalLong.of(9_000L));

    // then
    assertThat(registry.get("zeebe.backup.log.upload.lag.bytes").gauge().value()).isEqualTo(700.0);
    assertThat(registry.get("zeebe.backup.log.upload.held.bytes").gauge().value()).isEqualTo(900.0);
    assertThat(registry.get("zeebe.backup.log.upload.lag.seconds").gauge().value()).isEqualTo(1.0);
    assertThat(registry.get("zeebe.backup.log.upload.outage").gauge().value()).isZero();
    assertThat(registry.get("zeebe.backup.log.upload.errors").counter().count()).isZero();
  }

  @Test
  void shouldMeasureLagSecondsFromFirstLagWithoutPendingRecordTimestamp() {
    // given
    metrics.recordLag(300L, 300L);

    // when
    clockMillis.addAndGet(2_500L);
    metrics.recordLag(400L, 400L);

    // then
    assertThat(registry.get("zeebe.backup.log.upload.lag.seconds").gauge().value()).isEqualTo(2.5);
  }
}
