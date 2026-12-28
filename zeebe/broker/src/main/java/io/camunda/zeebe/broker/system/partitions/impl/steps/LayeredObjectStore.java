/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.metrics.MeteredObjectStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One partition component's view of the shared object store: {@link MeteredObjectStore} and {@link
 * TracingObjectStore} are placed inside the store's own concurrency limiting via {@link
 * BackupStore#objectStore(io.camunda.zeebe.backup.api.ObjectStoreLayer)}, so metrics measure
 * backend latency without permit wait. {@link #metrics()} only owns the partition's meters; closing
 * it never closes the store shared by the physical tenant.
 */
record LayeredObjectStore(ObjectStore store, MeteredObjectStore metrics) {

  static LayeredObjectStore open(
      final BackupStore backupStore,
      final MeterRegistry meterRegistry,
      final OpenTelemetry openTelemetry,
      final PartitionId partition,
      final String component) {
    final var metered = new AtomicReference<MeteredObjectStore>();
    final ObjectStore store =
        backupStore.objectStore(
            raw -> {
              final var meteredStore =
                  new MeteredObjectStore(raw, meterRegistry, Tags.of("component", component));
              metered.set(meteredStore);
              return new TracingObjectStore(meteredStore, openTelemetry, partition, component);
            });
    return new LayeredObjectStore(
        store,
        Objects.requireNonNull(metered.get(), "Expected the backup store to apply the layer"));
  }
}
