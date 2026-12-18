/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.context;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.exporter.test.ExporterTestConfiguration;
import io.camunda.zeebe.exporter.test.ExporterTestContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ExporterContextTest {
  private static final Logger LOG = LoggerFactory.getLogger(ExporterContextTest.class);
  private static final InstantSource FIXED_INSTANT_SOURCE =
      InstantSource.fixed(Instant.ofEpochMilli(123456789));

  public ExporterContext makeExporterContext(
      final PartitionId partitionId, final String exporterId, final MeterRegistry underlying) {
    return new ExporterContext(
        LOG,
        new ExporterTestConfiguration<>(exporterId, Collections.emptyMap()),
        partitionId,
        "",
        null,
        underlying,
        FIXED_INSTANT_SOURCE);
  }

  @Test
  void shouldDefaultExecutorOptionsIndependently() throws Exception {
    // given
    final var factory = Thread.ofPlatform().name("exporter-worker").factory();
    final var handler = new ThreadPoolExecutor.DiscardPolicy();
    try (final var broker =
        makeExporterContext(
            new PartitionId("tenant-a", 1), "TestExporter", new SimpleMeterRegistry())) {
      for (final var context : List.of(broker, new ExporterTestContext())) {
        // when
        try (final var defaults = context.createScheduledExecutor(1, null, null);
            final var named = context.createScheduledExecutor(1, factory, null);
            final var customPolicy = context.createScheduledExecutor(1, null, handler);
            final var custom = context.createScheduledExecutor(1, factory, handler)) {
          // then
          assertThat(
                  defaults.submit(() -> Thread.currentThread().isDaemon()).get(5, TimeUnit.SECONDS))
              .isFalse();
          assertThat(defaults.getRejectedExecutionHandler())
              .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
          assertThat(named.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS))
              .isEqualTo("exporter-worker");
          assertThat(named.getRejectedExecutionHandler())
              .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
          assertThat(customPolicy.getRejectedExecutionHandler()).isSameAs(handler);
          assertThat(custom.getThreadFactory()).isSameAs(factory);
          assertThat(custom.getRejectedExecutionHandler()).isSameAs(handler);
        }
      }
    }
  }

  @Test
  void shouldReturnDefaultPhysicalTenantId() {
    // given
    final var context =
        makeExporterContext(
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1),
            "TestExporter",
            new SimpleMeterRegistry());

    // when
    final var physicalTenantId = context.getPhysicalTenantId();

    // then
    assertThat(physicalTenantId).isEqualTo(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
  }

  @Test
  void shouldReturnExplicitPhysicalTenantId() {
    // given
    final var context =
        makeExporterContext(
            new PartitionId("tenant-a", 1), "TestExporter", new SimpleMeterRegistry());

    // when
    final var physicalTenantId = context.getPhysicalTenantId();

    // then
    assertThat(physicalTenantId).isEqualTo("tenant-a");
  }

  @Test
  void shouldAddTagsAndCleanupWhenClosed() {
    // given
    final var partitionId = new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1);
    final var exporterId = "MetricTestExporter";
    final var underlyingMeterRegistry = new SimpleMeterRegistry();
    final var context = makeExporterContext(partitionId, exporterId, underlyingMeterRegistry);
    final var meterRegistry = context.getMeterRegistry();
    final var allRegistries = List.of(meterRegistry, underlyingMeterRegistry);

    assertThat(meterRegistry.getMeters().size())
        .isEqualTo(0)
        .describedAs("Expected no metrics to be measured at start");

    // when
    final var timer = meterRegistry.timer("test");
    timer.record(11, TimeUnit.MILLISECONDS);

    final var expectedTags =
        Tags.of(
            "physicalTenant",
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
            "partition",
            "1",
            "exporterId",
            exporterId);

    // then
    allRegistries.forEach(
        mr ->
            assertThat(mr.timer("test", expectedTags).count())
                .isEqualTo(1)
                .describedAs("Expected exactly 1 observed test sample counted"));

    // when
    context.close();

    // then
    allRegistries.forEach(
        mr ->
            assertThat(mr.timer("test", expectedTags).count())
                .isEqualTo(0)
                .describedAs(
                    "Metrics should be removed from the registry when exporter is closed"));
  }
}
